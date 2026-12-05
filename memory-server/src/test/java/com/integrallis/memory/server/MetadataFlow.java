/*
 * Copyright 2026 Integrallis Software, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.integrallis.memory.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.classfile.attribute.StackMapFrameInfo;
import java.lang.classfile.instruction.ArrayLoadInstruction;
import java.lang.classfile.instruction.ArrayStoreInstruction;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.ConvertInstruction;
import java.lang.classfile.instruction.DiscontinuedInstruction;
import java.lang.classfile.instruction.ExceptionCatch;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.IncrementInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LabelTarget;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.LookupSwitchInstruction;
import java.lang.classfile.instruction.MonitorInstruction;
import java.lang.classfile.instruction.NewMultiArrayInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.NewPrimitiveArrayInstruction;
import java.lang.classfile.instruction.NewReferenceArrayInstruction;
import java.lang.classfile.instruction.OperatorInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.classfile.instruction.StackInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.classfile.instruction.TableSwitchInstruction;
import java.lang.classfile.instruction.ThrowInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Where a record's metadata goes, read from bytecode: the analysis behind {@code
 * TrustWritePathConformanceTest} (#529). A value is <em>tainted</em> when it came from {@code
 * MemoryRecord#metadata}, directly or through anything computed from it: a map copy of any kind
 * ({@code HashMap}, {@code LinkedHashMap}, {@code TreeMap}, {@code ConcurrentHashMap}, {@code
 * Map.copyOf}, {@code putAll}), a lambda that reads it, or a helper that returns it.
 *
 * <p>Each method's instructions are interpreted once over an abstract operand stack and locals, so
 * the analysis knows which value reaches each argument of each call. Branches are followed by the
 * class file's stack map frames: at a branch target the stack is the one the branches carried
 * there, checked against the frame's depth, so a misread instruction fails loudly instead of
 * shifting every later value. Calls into the scanned classes and into static methods of other
 * {@code com/integrallis/} classes are followed through per-method summaries (what reaches the
 * return value, what reaches a write, which arguments are tainted or fed by others); any other call
 * is conservative: when any input is tainted, its result and every reference input are.
 *
 * <p>Sinks: {@code MemoryRecord.create} and the canonical constructor, with a tainted argument;
 * {@code MemoryRecord#withMetadata}, with a tainted key or value, or a key that is not a constant
 * string (a key built at run time hides which key it writes); {@code MemoryRecord#withContent},
 * always, since it keeps the record's metadata, trust included, under new text; and {@code
 * EngineProvenance.withoutReserved}, always, as before. Sanitizers: {@code
 * EngineProvenance.forNewVersion}, which drops trust and verifications when the text changes, and
 * {@code TrustCredentials}, the one place trust may come from: their results are clean and they
 * spread no taint.
 *
 * <p>Limits, written down so a flat result is not read as more than it is: fields are not tracked
 * (a metadata map stored in a field and read back elsewhere is clean); a call through an interface
 * or a class outside the scanned set is conservative, not followed; locals are tracked in
 * instruction order, so a value assigned late in a loop body and read early in the next iteration
 * is missed; recursion is cut at the first repeat, with an empty summary.
 */
final class MetadataFlow {

  static final String RECORD = "com/integrallis/memory/api/model/MemoryRecord";
  static final String PROVENANCE = "com/integrallis/memory/api/provenance/EngineProvenance";
  static final String CREDENTIALS = "com/integrallis/memory/server/access/TrustCredentials";

  /** Keys only a credential or a credentialed verifier may write. */
  static final Set<String> TRUST_KEYS = Set.of("trust", "trustRaisedBy");

  static final String VERIFIED_KEY = "verified";

  /** An abstract value: whether it is tainted, which parameters reach it, its constant if any. */
  static final class Value {
    boolean tainted;
    final Set<Integer> params = new HashSet<>();
    final String constant;

    Value(String constant) {
      this.constant = constant;
    }

    static Value fresh() {
      return new Value(null);
    }

    static Value tainted() {
      var value = fresh();
      value.tainted = true;
      return value;
    }

    /** Takes in {@code other}'s taint and parameters; true when this changed. */
    boolean absorb(Value other) {
      var changed = other.tainted && !tainted;
      tainted |= other.tainted;
      changed |= params.addAll(other.params);
      return changed;
    }

    static Value join(Value a, Value b) {
      if (a == b) {
        return a;
      }
      var out = new Value(java.util.Objects.equals(a.constant, b.constant) ? a.constant : null);
      out.absorb(a);
      out.absorb(b);
      return out;
    }
  }

  /**
   * What calling a method does, as seen from its caller.
   *
   * @param returnsTainted the return value is tainted by a read inside the method
   * @param returnParams the parameters that reach the return value
   * @param writeParams the parameters that reach a write (a sink) inside it
   * @param taintsParams the parameters it taints by a read inside it ({@code putAll})
   * @param feeds per parameter, the other parameters that flow into it
   * @param keys the trust and verified keys it loads, itself or through scanned callees
   * @param credentialed it calls {@code TrustCredentials#trustFor}, itself or through callees
   * @param writes it writes a record, itself or through scanned callees
   */
  record Summary(
      boolean returnsTainted,
      Set<Integer> returnParams,
      Set<Integer> writeParams,
      Set<Integer> taintsParams,
      Map<Integer, Set<Integer>> feeds,
      Set<String> keys,
      boolean credentialed,
      boolean writes) {
    static final Summary EMPTY =
        new Summary(false, Set.of(), Set.of(), Set.of(), Map.of(), Set.of(), false, false);
  }

  /** A method: owner internal name, name, descriptor. */
  record Ref(String owner, String name, String descriptor) {}

  private record Result(Summary summary, List<String> findings) {}

  private final Predicate<String> scanned;
  private final Map<String, Optional<ClassModel>> classes = new HashMap<>();
  private final Map<Ref, Result> results = new HashMap<>();
  private final Set<Ref> inProgress = new HashSet<>();

  /**
   * @param scanned which classes (internal names) are the code under test: their findings are
   *     reported and their instance methods followed
   */
  MetadataFlow(Predicate<String> scanned) {
    this.scanned = scanned;
  }

  /** Every finding in {@code className}'s methods, as {@code rule Class#method -> Callee#n}. */
  List<String> findings(String className) {
    var out = new ArrayList<String>();
    var model = load(className).orElseThrow(() -> new IllegalStateException(className));
    for (var method : model.methods()) {
      var ref =
          new Ref(className, method.methodName().stringValue(), method.methodType().stringValue());
      out.addAll(result(ref).findings());
    }
    return out;
  }

  private Result result(Ref ref) {
    var known = results.get(ref);
    if (known != null) {
      return known;
    }
    if (!inProgress.add(ref)) {
      return new Result(Summary.EMPTY, List.of());
    }
    try {
      var method = method(ref);
      var computed =
          method.flatMap(MethodModel::code).isEmpty()
              ? new Result(Summary.EMPTY, List.of())
              : new Interpretation(ref, method.get()).run();
      results.put(ref, computed);
      return computed;
    } finally {
      inProgress.remove(ref);
    }
  }

  private Optional<MethodModel> method(Ref ref) {
    var owner = ref.owner();
    var seen = new HashSet<String>();
    while (owner != null && seen.add(owner)) {
      var model = load(owner);
      if (model.isEmpty()) {
        return Optional.empty();
      }
      for (var method : model.get().methods()) {
        if (method.methodName().stringValue().equals(ref.name())
            && method.methodType().stringValue().equals(ref.descriptor())) {
          return Optional.of(method);
        }
      }
      // An inherited method of a scanned class is the superclass's, when that is scanned too.
      owner = model.get().superclass().map(c -> c.asInternalName()).filter(scanned).orElse(null);
    }
    return Optional.empty();
  }

  private Optional<ClassModel> load(String internalName) {
    return classes.computeIfAbsent(
        internalName,
        name -> {
          try (InputStream in =
              MetadataFlow.class.getClassLoader().getResourceAsStream(name + ".class")) {
            return in == null
                ? Optional.empty()
                : Optional.of(ClassFile.of().parse(in.readAllBytes()));
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
  }

  /** Whether a call is followed through its summary rather than treated conservatively. */
  private boolean followed(Ref callee, boolean isStatic) {
    if (callee.owner().equals(RECORD) || callee.owner().startsWith(CREDENTIALS)) {
      return false;
    }
    if (scanned.test(callee.owner())) {
      return true;
    }
    // A static helper elsewhere in the codebase runs as surely as adapter code does.
    return isStatic
        && callee.owner().startsWith("com/integrallis/")
        && !callee.owner().equals(PROVENANCE);
  }

  /** Whether {@code ref} resolves to a method with a body; an abstract one is not followed. */
  private boolean hasCode(Ref ref) {
    return method(ref).flatMap(MethodModel::code).isPresent();
  }

  static String simple(String internalName) {
    return internalName.substring(internalName.lastIndexOf('/') + 1);
  }

  /** One method's interpretation. */
  private final class Interpretation {
    private final Ref ref;
    private final CodeModel code;
    private final boolean report;
    private final String site;

    private final List<Value> stack = new ArrayList<>();
    private final Map<Integer, Value> locals = new HashMap<>();
    private final List<Value> params = new ArrayList<>();
    private final Map<java.lang.classfile.Label, List<Value>> pending = new HashMap<>();
    private final Map<java.lang.classfile.Label, Integer> frameDepth = new HashMap<>();
    private final Set<java.lang.classfile.Label> handlers = new HashSet<>();
    private boolean live = true;

    private boolean returnsTainted;
    private final Set<Integer> returnParams = new HashSet<>();
    private final Set<Integer> writeParams = new HashSet<>();
    private final Set<String> keys = new HashSet<>();
    private boolean credentialed;
    private final List<String> writeSites = new ArrayList<>();
    private final Set<String> findings = new LinkedHashSet<>();
    private final Map<String, Integer> occurrences = new HashMap<>();

    Interpretation(Ref ref, MethodModel method) {
      this.ref = ref;
      this.code = method.code().orElseThrow();
      this.report = scanned.test(ref.owner());
      this.site = simple(ref.owner()) + "#" + ref.name();
      var isStatic = (method.flags().flagsMask() & ClassFile.ACC_STATIC) != 0;
      var slot = 0;
      var index = 0;
      if (!isStatic) {
        var self = Value.fresh();
        self.params.add(index++);
        params.add(self);
        locals.put(slot++, self);
      }
      for (var type : MethodTypeDesc.ofDescriptor(ref.descriptor()).parameterList()) {
        var value = Value.fresh();
        value.params.add(index++);
        params.add(value);
        locals.put(slot, value);
        slot += TypeKind.from(type).slotSize();
      }
      code.findAttribute(Attributes.stackMapTable())
          .ifPresent(
              table -> {
                for (var frame : table.entries()) {
                  var depth = 0;
                  for (var type : frame.stack()) {
                    depth +=
                        type == StackMapFrameInfo.SimpleVerificationTypeInfo.LONG
                                || type == StackMapFrameInfo.SimpleVerificationTypeInfo.DOUBLE
                            ? 2
                            : 1;
                  }
                  frameDepth.put(frame.target(), depth);
                }
              });
      for (var handler : code.exceptionHandlers()) {
        handlers.add(handler.handler());
      }
    }

    Result run() {
      for (var element : code) {
        switch (element) {
          case LabelTarget target -> arrive(target.label());
          case ExceptionCatch ignored -> {}
          case java.lang.classfile.Instruction instruction -> {
            if (live) {
              step(instruction);
            }
          }
          default -> {}
        }
      }
      var taintsParams = new HashSet<Integer>();
      var feeds = new HashMap<Integer, Set<Integer>>();
      for (var i = 0; i < params.size(); i++) {
        var value = params.get(i);
        if (value.tainted) {
          taintsParams.add(i);
        }
        var in = new HashSet<>(value.params);
        in.remove(i);
        if (!in.isEmpty()) {
          feeds.put(i, in);
        }
      }
      for (var write : writeSites) {
        if (keys.stream().anyMatch(TRUST_KEYS::contains) && !credentialed) {
          findings.add("sets-trust " + site + " -> " + write);
        }
        if (keys.contains(VERIFIED_KEY)) {
          findings.add("sets-verified " + site + " -> " + write);
        }
      }
      var summary =
          new Summary(
              returnsTainted,
              Set.copyOf(returnParams),
              Set.copyOf(writeParams),
              Set.copyOf(taintsParams),
              Map.copyOf(feeds),
              Set.copyOf(keys),
              credentialed,
              !writeSites.isEmpty());
      return new Result(summary, report ? List.copyOf(findings) : List.of());
    }

    // ---------------------------------------------------------------- control flow

    private void arrive(java.lang.classfile.Label label) {
      var carried = pending.remove(label);
      if (handlers.contains(label)) {
        stack.clear();
        push(Value.fresh(), 1);
        live = true;
        return;
      }
      if (!live) {
        stack.clear();
        if (carried != null) {
          stack.addAll(carried);
        } else if (frameDepth.containsKey(label)) {
          // Reached only by a backward jump: the frame says how deep the stack is.
          for (var i = 0; i < frameDepth.get(label); i++) {
            stack.add(Value.fresh());
          }
        }
        live = carried != null || frameDepth.containsKey(label);
      } else if (carried != null) {
        merge(carried);
      }
      var depth = frameDepth.get(label);
      if (live && depth != null && depth != stack.size()) {
        throw new IllegalStateException(
            site + ": stack depth " + stack.size() + " at a frame of depth " + depth);
      }
    }

    private void merge(List<Value> other) {
      if (other.size() != stack.size()) {
        throw new IllegalStateException(
            site + ": branches meet with stacks " + other.size() + " and " + stack.size());
      }
      for (var i = 0; i < stack.size(); i++) {
        stack.set(i, Value.join(stack.get(i), other.get(i)));
      }
    }

    private void branchTo(java.lang.classfile.Label label) {
      var copy = List.copyOf(stack);
      pending.merge(
          label,
          copy,
          (a, b) -> {
            var out = new ArrayList<Value>(a.size());
            for (var i = 0; i < a.size(); i++) {
              out.add(Value.join(a.get(i), b.get(i)));
            }
            return out;
          });
    }

    // ---------------------------------------------------------------- the operand stack

    private void push(Value value, int size) {
      for (var i = 0; i < size; i++) {
        stack.add(value);
      }
    }

    private Value pop(int size) {
      if (stack.size() < size) {
        throw new IllegalStateException(site + ": stack underflow");
      }
      Value top = null;
      for (var i = 0; i < size; i++) {
        top = stack.removeLast();
      }
      return top;
    }

    private void popSlots(int slots) {
      pop(slots);
    }

    // ---------------------------------------------------------------- instructions

    private void step(java.lang.classfile.Instruction instruction) {
      switch (instruction) {
        case LoadInstruction load ->
            push(locals.getOrDefault(load.slot(), Value.fresh()), load.typeKind().slotSize());
        case StoreInstruction store -> locals.put(store.slot(), pop(store.typeKind().slotSize()));
        case IncrementInstruction ignored -> {}
        case ConstantInstruction constant -> {
          var text = constant.constantValue() instanceof String s ? s : null;
          if (text != null && (TRUST_KEYS.contains(text) || VERIFIED_KEY.equals(text))) {
            keys.add(text);
          }
          push(new Value(text), constant.typeKind().slotSize());
        }
        case StackInstruction op -> stackOp(op.opcode());
        case OperatorInstruction op -> operator(op);
        case ConvertInstruction convert -> {
          pop(convert.fromType().slotSize());
          push(Value.fresh(), convert.toType().slotSize());
        }
        case TypeCheckInstruction check -> {
          var value = pop(1);
          push(check.opcode() == Opcode.CHECKCAST ? value : Value.fresh(), 1);
        }
        case FieldInstruction field -> {
          var size = TypeKind.from(field.typeSymbol()).slotSize();
          switch (field.opcode()) {
            case GETSTATIC -> push(Value.fresh(), size);
            case PUTSTATIC -> pop(size);
            case GETFIELD -> {
              pop(1);
              push(Value.fresh(), size);
            }
            case PUTFIELD -> {
              pop(size);
              pop(1);
            }
            default -> throw new IllegalStateException(field.opcode().toString());
          }
        }
        case NewObjectInstruction ignored -> push(Value.fresh(), 1);
        case NewPrimitiveArrayInstruction ignored -> {
          pop(1);
          push(Value.fresh(), 1);
        }
        case NewReferenceArrayInstruction ignored -> {
          pop(1);
          push(Value.fresh(), 1);
        }
        case NewMultiArrayInstruction multi -> {
          popSlots(multi.dimensions());
          push(Value.fresh(), 1);
        }
        case ArrayLoadInstruction load -> {
          pop(1);
          var array = pop(1);
          var out = Value.fresh();
          out.absorb(array);
          push(out, load.typeKind().slotSize());
        }
        case ArrayStoreInstruction store -> {
          var value = pop(store.typeKind().slotSize());
          pop(1);
          pop(1).absorb(value);
        }
        case BranchInstruction branch -> {
          switch (branch.opcode()) {
            case GOTO, GOTO_W -> {
              branchTo(branch.target());
              live = false;
            }
            case IF_ICMPEQ,
                IF_ICMPNE,
                IF_ICMPLT,
                IF_ICMPGE,
                IF_ICMPGT,
                IF_ICMPLE,
                IF_ACMPEQ,
                IF_ACMPNE -> {
              pop(1);
              pop(1);
              branchTo(branch.target());
            }
            default -> {
              pop(1);
              branchTo(branch.target());
            }
          }
        }
        case LookupSwitchInstruction lookup -> {
          pop(1);
          branchTo(lookup.defaultTarget());
          lookup.cases().forEach(c -> branchTo(c.target()));
          live = false;
        }
        case TableSwitchInstruction table -> {
          pop(1);
          branchTo(table.defaultTarget());
          table.cases().forEach(c -> branchTo(c.target()));
          live = false;
        }
        case ReturnInstruction ret -> {
          if (ret.typeKind() != TypeKind.VOID) {
            var value = pop(ret.typeKind().slotSize());
            if (ret.typeKind() == TypeKind.REFERENCE) {
              returnsTainted |= value.tainted;
              returnParams.addAll(value.params);
            }
          }
          live = false;
        }
        case ThrowInstruction ignored -> {
          pop(1);
          live = false;
        }
        case MonitorInstruction ignored -> pop(1);
        case InvokeInstruction call -> invoke(call);
        case InvokeDynamicInstruction indy -> invokeDynamic(indy);
        case DiscontinuedInstruction ignored ->
            throw new IllegalStateException(site + ": jsr/ret is not supported");
        default -> {} // nop
      }
    }

    private void stackOp(Opcode opcode) {
      var n = stack.size();
      switch (opcode) {
        case POP -> popSlots(1);
        case POP2 -> popSlots(2);
        case DUP -> stack.add(stack.get(n - 1));
        case DUP_X1 -> stack.add(n - 2, stack.get(n - 1));
        case DUP_X2 -> stack.add(n - 3, stack.get(n - 1));
        case DUP2 -> {
          stack.add(stack.get(n - 2));
          stack.add(stack.get(n - 1));
        }
        case DUP2_X1 -> {
          var a = stack.get(n - 2);
          var b = stack.get(n - 1);
          stack.add(n - 3, b);
          stack.add(n - 3, a);
        }
        case DUP2_X2 -> {
          var a = stack.get(n - 2);
          var b = stack.get(n - 1);
          stack.add(n - 4, b);
          stack.add(n - 4, a);
        }
        case SWAP -> {
          var top = stack.removeLast();
          stack.add(n - 2, top);
        }
        default -> throw new IllegalStateException(opcode.toString());
      }
    }

    private void operator(OperatorInstruction op) {
      var opcode = op.opcode();
      switch (opcode) {
        case INEG, FNEG -> {
          pop(1);
          push(Value.fresh(), 1);
        }
        case LNEG, DNEG -> {
          pop(2);
          push(Value.fresh(), 2);
        }
        case ARRAYLENGTH -> {
          pop(1);
          push(Value.fresh(), 1);
        }
        case LCMP, DCMPL, DCMPG -> {
          pop(2);
          pop(2);
          push(Value.fresh(), 1);
        }
        case FCMPL, FCMPG -> {
          pop(1);
          pop(1);
          push(Value.fresh(), 1);
        }
        case LSHL, LSHR, LUSHR -> {
          pop(1);
          pop(2);
          push(Value.fresh(), 2);
        }
        default -> {
          var size = op.typeKind().slotSize();
          pop(size);
          pop(size);
          push(Value.fresh(), size);
        }
      }
    }

    // ---------------------------------------------------------------- calls

    private String occurrence(Ref callee) {
      var key = simple(callee.owner()) + "#" + callee.name();
      return key + "#" + occurrences.merge(key, 1, Integer::sum);
    }

    /** Pops a call's arguments, receiver first in the result, in parameter order. */
    private List<Value> arguments(MethodTypeDesc type, boolean withReceiver) {
      var args = new ArrayList<Value>();
      var parameters = type.parameterList();
      for (var i = parameters.size() - 1; i >= 0; i--) {
        args.addFirst(pop(TypeKind.from(parameters.get(i)).slotSize()));
      }
      if (withReceiver) {
        args.addFirst(pop(1));
      }
      return args;
    }

    private static boolean reference(ClassDesc type) {
      return !type.isPrimitive();
    }

    private void invoke(InvokeInstruction call) {
      var callee =
          new Ref(
              call.owner().asInternalName(), call.name().stringValue(), call.type().stringValue());
      var type = call.typeSymbol();
      var isStatic = call.opcode() == Opcode.INVOKESTATIC;
      var args = arguments(type, !isStatic);
      var returns = type.returnType();
      var result = apply(callee, args, type, isStatic);
      if (!returns.descriptorString().equals("V")) {
        push(result, TypeKind.from(returns).slotSize());
      }
    }

    private void invokeDynamic(InvokeDynamicInstruction indy) {
      var type = indy.typeSymbol();
      var args = arguments(type, false);
      var result = Value.fresh();
      args.forEach(result::absorb);
      var bootstrap = indy.bootstrapMethod().owner().descriptorString();
      if (bootstrap.equals("Ljava/lang/invoke/LambdaMetafactory;")
          && indy.bootstrapArgs().size() > 1
          && indy.bootstrapArgs().get(1) instanceof DirectMethodHandleDesc handle) {
        // A lambda or method reference: the captured values are the implementation's first
        // parameters, and what it reads or writes happens when the function runs.
        var impl =
            new Ref(
                handle.owner().descriptorString().substring(1).replace(";", ""),
                handle.methodName(),
                handle.lookupDescriptor());
        var isStatic =
            handle.kind() == DirectMethodHandleDesc.Kind.STATIC
                || handle.kind() == DirectMethodHandleDesc.Kind.INTERFACE_STATIC;
        if (followed(impl, isStatic) && hasCode(impl)) {
          var summary = result(impl).summary();
          result.tainted |= summary.returnsTainted() || !summary.taintsParams().isEmpty();
          var carries = false;
          for (var i : summary.writeParams()) {
            carries |= i < args.size() && args.get(i).tainted;
          }
          if (carries) {
            var at = occurrence(impl);
            findings.add("copies-metadata " + site + " -> " + at);
            if (scanned.test(impl.owner())) {
              keys.addAll(summary.keys());
              credentialed |= summary.credentialed();
              writeSites.add(at);
            }
          } else {
            inherit(summary, impl);
          }
        } else if (impl.owner().equals(RECORD)) {
          // A method reference to a MemoryRecord method: MemoryRecord::metadata hands the map
          // out when it runs; ::withContent keeps it under new text.
          if (impl.name().equals("metadata")) {
            result.tainted = true;
          } else if (impl.name().equals("withContent")) {
            findings.add("copies-metadata " + site + " -> " + occurrence(impl));
          }
        }
      }
      var returns = type.returnType();
      push(result, TypeKind.from(returns).slotSize());
    }

    /** What a followed callee's transitive facts add to this method's. */
    private void inherit(Summary summary, Ref callee) {
      if (scanned.test(callee.owner())) {
        keys.addAll(summary.keys());
        credentialed |= summary.credentialed();
        if (summary.writes()) {
          writeSites.add(occurrence(callee));
        }
      }
    }

    private Value apply(Ref callee, List<Value> args, MethodTypeDesc type, boolean isStatic) {
      var owner = callee.owner();
      var name = callee.name();
      if (owner.equals(RECORD)) {
        return record(callee, args);
      }
      if (owner.equals(PROVENANCE) && name.equals("forNewVersion")) {
        return Value.fresh();
      }
      if (owner.startsWith(CREDENTIALS)) {
        if (name.equals("trustFor")) {
          credentialed = true;
        }
        return Value.fresh();
      }
      if (owner.equals(PROVENANCE) && name.equals("withoutReserved")) {
        findings.add("copies-metadata " + site + " -> " + occurrence(callee));
      }
      if (followed(callee, isStatic) && hasCode(callee)) {
        var summary = result(callee).summary();
        for (var entry : summary.feeds().entrySet()) {
          for (var from : entry.getValue()) {
            if (entry.getKey() < args.size() && from < args.size()) {
              args.get(entry.getKey()).absorb(args.get(from));
            }
          }
        }
        for (var i : summary.taintsParams()) {
          if (i < args.size()) {
            args.get(i).tainted = true;
          }
        }
        String writeSite = null;
        for (var i : summary.writeParams()) {
          if (i < args.size()) {
            var arg = args.get(i);
            writeParams.addAll(arg.params);
            if (arg.tainted) {
              if (writeSite == null) {
                writeSite = occurrence(callee);
              }
              findings.add("copies-metadata " + site + " -> " + writeSite);
            }
          }
        }
        if (writeSite == null) {
          inherit(summary, callee);
        } else if (scanned.test(owner)) {
          keys.addAll(summary.keys());
          credentialed |= summary.credentialed();
          writeSites.add(writeSite);
        }
        var result = Value.fresh();
        result.tainted = summary.returnsTainted();
        for (var i : summary.returnParams()) {
          if (i < args.size()) {
            result.absorb(args.get(i));
          }
        }
        return result;
      }
      // Anything else: conservative. A tainted input taints the result and every reference
      // input, since the call may store one input in another (putAll, put, add).
      var result = Value.fresh();
      args.forEach(result::absorb);
      if (result.tainted || !result.params.isEmpty()) {
        var parameters = type.parameterList();
        var offset = isStatic ? 0 : 1;
        for (var i = 0; i < args.size(); i++) {
          var isReference = i < offset || reference(parameters.get(i - offset));
          if (isReference) {
            args.get(i).absorb(result);
          }
        }
      }
      return result;
    }

    /** The MemoryRecord calls: the source, and the writes. */
    private Value record(Ref callee, List<Value> args) {
      switch (callee.name()) {
        case "metadata" -> {
          return Value.tainted();
        }
        case "create", "<init>" -> {
          var write = occurrence(callee);
          writeSites.add(write);
          // The receiver of <init> is the record being built, not an input.
          var inputs = callee.name().equals("<init>") ? args.subList(1, args.size()) : args;
          for (var arg : inputs) {
            writeParams.addAll(arg.params);
            if (arg.tainted) {
              findings.add("copies-metadata " + site + " -> " + write);
            }
          }
          return Value.fresh();
        }
        case "withMetadata" -> {
          var write = occurrence(callee);
          writeSites.add(write);
          var key = args.get(1);
          var value = args.get(2);
          if (key.constant == null) {
            findings.add("sets-unknown-key " + site + " -> " + write);
          }
          for (var arg : List.of(key, value)) {
            writeParams.addAll(arg.params);
            if (arg.tainted) {
              findings.add("copies-metadata " + site + " -> " + write);
            }
          }
          return Value.fresh();
        }
        case "withContent" -> {
          var write = occurrence(callee);
          writeSites.add(write);
          findings.add("copies-metadata " + site + " -> " + write);
          return Value.fresh();
        }
        default -> {
          return Value.fresh();
        }
      }
    }
  }
}
