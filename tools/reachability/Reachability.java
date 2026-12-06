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

/*
 * Reachability gate: a feature no shipped surface can reach is not a feature.
 *
 * Between 2026-11-03 and 2026-11-17 about fifteen features landed in the library modules with unit
 * tests and their issues were closed, while nothing an application touches (the server, the CLI,
 * the MCP servers, the Spring AI and LangChain4j adapters) could turn them on. Unit tests cannot
 * catch that: they call the class directly. This program builds a conservative call graph from the
 * compiled surfaces and fails when a public method of a library module is never reached from one,
 * unless an allowlist entry says why it is legitimately library-only.
 *
 * Conservative means it over-approximates reachability: a virtual call reaches every override in
 * every indexed subtype, a method handle in an invokedynamic reaches its target, a class registered
 * in META-INF/services is seeded whole, and an instantiated class has every method that implements
 * an external (non-indexed) supertype seeded, because a framework may call it. A method reported
 * here is therefore unreachable from every surface for certain, as far as bytecode shows;
 * reflection by string name is the one route it cannot see, and the allowlist names those cases.
 *
 * Usage (JDK 25 source launcher; no dependencies):
 *   java tools/reachability/Reachability.java --allowlist <file>
 *        --library <classesDir> ... --surface <classesDir> ... [--services <resourcesDir> ...]
 *
 * An allowlist entry is {@code class}, {@code class#method} (every overload) or {@code
 * class#method(descriptor)} (that overload only, as the report prints it), then the reason.
 *
 * Exit 0: clean. Exit 1: unreachable methods not allowlisted, or allowlist entries that are stale
 * (now reachable, or naming nothing), or entries without a reason.
 */

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.MethodHandleEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.reflect.AccessFlag;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

public final class Reachability {

  record Key(String owner, String name, String desc) {
    @Override
    public String toString() {
      return owner + "#" + name + desc;
    }
  }

  private final Map<String, ClassModel> classes = new HashMap<>();
  private final Set<String> libraryClasses = new HashSet<>();
  private final Set<String> surfaceClasses = new HashSet<>();
  private final Map<String, Set<String>> subtypes = new HashMap<>();
  private final Set<Key> reached = new HashSet<>();
  private final Set<String> instantiated = new HashSet<>();
  private final Deque<Key> work = new ArrayDeque<>();

  public static void main(String[] args) throws IOException {
    var library = new ArrayList<Path>();
    var surface = new ArrayList<Path>();
    var services = new ArrayList<Path>();
    Path allowlist = null;
    List<Path> target = null;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--library" -> target = library;
        case "--surface" -> target = surface;
        case "--services" -> target = services;
        case "--allowlist" -> {
          allowlist = Path.of(args[++i]);
          target = null;
        }
        default -> {
          if (target == null) {
            throw new IllegalArgumentException("unexpected argument " + args[i]);
          }
          target.add(Path.of(args[i]));
        }
      }
    }
    if (allowlist == null || library.isEmpty() || surface.isEmpty()) {
      System.err.println(
          "usage: Reachability --allowlist <file> --library <dir>... --surface <dir>..."
              + " [--services <dir>...]");
      System.exit(2);
    }
    var gate = new Reachability();
    for (var dir : library) {
      gate.load(dir, gate.libraryClasses);
    }
    for (var dir : surface) {
      gate.load(dir, gate.surfaceClasses);
    }
    gate.indexSubtypes();
    gate.seedSurfaces();
    for (var dir : services) {
      gate.seedServices(dir);
    }
    gate.run();
    System.exit(gate.report(allowlist));
  }

  private void load(Path dir, Set<String> into) throws IOException {
    if (!Files.isDirectory(dir)) {
      throw new IOException("not a classes directory: " + dir);
    }
    try (Stream<Path> files = Files.walk(dir)) {
      for (var file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".class"))::iterator) {
        if (file.getFileName().toString().equals("module-info.class")) {
          continue;
        }
        var model = ClassFile.of().parse(Files.readAllBytes(file));
        var name = model.thisClass().asInternalName();
        classes.put(name, model);
        into.add(name);
      }
    }
  }

  private void indexSubtypes() {
    for (var model : classes.values()) {
      var name = model.thisClass().asInternalName();
      for (var parent : supertypes(model)) {
        subtypes.computeIfAbsent(parent, k -> new HashSet<>()).add(name);
      }
    }
  }

  private static List<String> supertypes(ClassModel model) {
    var out = new ArrayList<String>();
    model.superclass().ifPresent(s -> out.add(s.asInternalName()));
    model.interfaces().forEach(i -> out.add(i.asInternalName()));
    return out;
  }

  private void seedSurfaces() {
    for (var name : surfaceClasses) {
      seedWhole(name);
    }
  }

  private void seedWhole(String name) {
    var model = classes.get(name);
    if (model == null) {
      return;
    }
    instantiated.add(name);
    for (var method : model.methods()) {
      enqueue(new Key(name, method.methodName().stringValue(), method.methodType().stringValue()));
    }
  }

  /** ServiceLoader providers are instantiated by name, which no bytecode reference shows. */
  private void seedServices(Path resources) throws IOException {
    var dir = resources.resolve("META-INF/services");
    if (!Files.isDirectory(dir)) {
      return;
    }
    try (Stream<Path> files = Files.list(dir)) {
      for (var file : (Iterable<Path>) files::iterator) {
        for (var line : Files.readAllLines(file)) {
          var provider = line.replaceAll("#.*", "").strip();
          if (!provider.isEmpty()) {
            seedWhole(provider.replace('.', '/'));
          }
        }
      }
    }
  }

  private void enqueue(Key key) {
    if (classes.containsKey(key.owner()) && reached.add(key)) {
      work.add(key);
    }
  }

  private void run() {
    while (!work.isEmpty()) {
      var key = work.poll();
      var model = classes.get(key.owner());
      findMethod(model, key.name(), key.desc()).ifPresent(m -> scan(key.owner(), m));
    }
  }

  private static Optional<MethodModel> findMethod(ClassModel model, String name, String desc) {
    for (var m : model.methods()) {
      if (m.methodName().equalsString(name) && m.methodType().equalsString(desc)) {
        return Optional.of(m);
      }
    }
    return Optional.empty();
  }

  private void scan(String owner, MethodModel method) {
    method
        .code()
        .ifPresent(
            code -> {
              for (var element : code) {
                switch (element) {
                  case InvokeInstruction invoke ->
                      call(
                          invoke.owner().asInternalName(),
                          invoke.name().stringValue(),
                          invoke.type().stringValue());
                  case InvokeDynamicInstruction indy -> {
                    for (var arg : indy.invokedynamic().bootstrap().arguments()) {
                      if (arg instanceof MethodHandleEntry handle) {
                        handle(handle);
                      }
                    }
                    if (indy.invokedynamic().bootstrap().bootstrapMethod().reference()
                        instanceof MemberRefEntry bsm) {
                      call(
                          bsm.owner().asInternalName(),
                          bsm.name().stringValue(),
                          bsm.type().stringValue());
                    }
                  }
                  case NewObjectInstruction alloc -> instantiate(alloc.className().asInternalName());
                  default -> {}
                }
              }
            });
    // Annotation-driven and record machinery reach static initialisers and constructors.
    findMethod(classes.get(owner), "<clinit>", "()V")
        .ifPresent(m -> enqueue(new Key(owner, "<clinit>", "()V")));
  }

  private void handle(MethodHandleEntry handle) {
    var ref = handle.reference();
    call(ref.owner().asInternalName(), ref.name().stringValue(), ref.type().stringValue());
    if (ref.name().equalsString("<init>")) {
      instantiate(ref.owner().asInternalName());
    }
  }

  /**
   * A call reaches the declaration it names or inherits, and every override of it in every indexed
   * subtype of the receiver's static type (virtual and interface dispatch, over-approximated).
   */
  private void call(String owner, String name, String desc) {
    if (name.equals("<init>")) {
      instantiate(owner);
      enqueue(new Key(owner, name, desc));
      return;
    }
    // the declaration, possibly inherited from an indexed supertype
    var seen = new HashSet<String>();
    var up = new ArrayDeque<String>();
    up.add(owner);
    while (!up.isEmpty()) {
      var c = up.poll();
      if (!seen.add(c)) {
        continue;
      }
      var model = classes.get(c);
      if (model == null) {
        continue;
      }
      if (findMethod(model, name, desc).isPresent()) {
        enqueue(new Key(c, name, desc));
      }
      up.addAll(supertypes(model));
    }
    // every override below
    var down = new ArrayDeque<String>(subtypes.getOrDefault(owner, Set.of()));
    var visited = new HashSet<String>();
    while (!down.isEmpty()) {
      var c = down.poll();
      if (!visited.add(c)) {
        continue;
      }
      enqueue(new Key(c, name, desc));
      down.addAll(subtypes.getOrDefault(c, Set.of()));
    }
  }

  /**
   * An instance handed to code outside the index (the JDK, Spring, Jackson, the MCP SDK) may have
   * any method that implements an external supertype called on it. Seed those.
   */
  private void instantiate(String name) {
    if (!instantiated.add(name)) {
      return;
    }
    var model = classes.get(name);
    if (model == null) {
      return;
    }
    var indexedDeclared = new HashSet<String>();
    // Signatures an external supertype declares, read by reflection when the type is on this
    // JVM's class path (the JDK's are); an external type that cannot be loaded (Spring, the MCP
    // SDK) makes every method not declared by an indexed supertype a possible callback.
    var externalSigs = new HashSet<String>();
    var unloadable = false;
    var up = new ArrayDeque<String>(supertypes(model));
    var seen = new HashSet<String>();
    while (!up.isEmpty()) {
      var c = up.poll();
      if (!seen.add(c)) {
        continue;
      }
      var sup = classes.get(c);
      if (sup == null) {
        try {
          var type = Class.forName(c.replace('/', '.'), false, Reachability.class.getClassLoader());
          for (var m : type.getMethods()) {
            externalSigs.add(m.getName() + signature(m));
          }
          for (var m : type.getDeclaredMethods()) {
            externalSigs.add(m.getName() + signature(m));
          }
        } catch (ClassNotFoundException | LinkageError e) {
          unloadable = true;
        }
        continue;
      }
      for (var m : sup.methods()) {
        indexedDeclared.add(m.methodName().stringValue() + m.methodType().stringValue());
      }
      up.addAll(supertypes(sup));
    }
    for (var m : model.methods()) {
      var sig = m.methodName().stringValue() + m.methodType().stringValue();
      if (m.flags().has(AccessFlag.STATIC) || m.methodName().stringValue().startsWith("<")) {
        continue;
      }
      if (externalSigs.contains(sig) || (unloadable && !indexedDeclared.contains(sig))) {
        enqueue(new Key(name, m.methodName().stringValue(), m.methodType().stringValue()));
      }
    }
  }

  private static String signature(java.lang.reflect.Method m) {
    return java.lang.invoke.MethodType.methodType(m.getReturnType(), m.getParameterTypes())
        .descriptorString();
  }

  // ---------------------------------------------------------------- report

  private int report(Path allowlistFile) throws IOException {
    var unreached = new TreeMap<String, TreeSet<String>>();
    var wholeClass = new TreeSet<String>();
    for (var name : libraryClasses) {
      var model = classes.get(name);
      if (!reportable(model)) {
        continue;
      }
      var missing = new TreeSet<String>();
      var total = 0;
      for (var m : model.methods()) {
        if (!reportable(model, m)) {
          continue;
        }
        total++;
        var key = new Key(name, m.methodName().stringValue(), m.methodType().stringValue());
        if (!reached.contains(key)) {
          missing.add(m.methodName().stringValue() + m.methodType().stringValue());
        }
      }
      if (total > 0 && missing.size() == total && !anyReached(name)) {
        wholeClass.add(dotted(name));
      } else if (!missing.isEmpty()) {
        unreached.put(dotted(name), missing);
      }
    }

    var allow = readAllowlist(allowlistFile);
    var problems = new ArrayList<String>();
    var used = new HashSet<String>();
    for (var c : wholeClass) {
      if (allow.containsKey(c)) {
        used.add(c);
      } else {
        problems.add("UNREACHABLE CLASS  " + c);
      }
    }
    for (var e : unreached.entrySet()) {
      if (allow.containsKey(e.getKey())) {
        used.add(e.getKey());
        continue;
      }
      for (var m : e.getValue()) {
        // An entry names a method, every overload, or one overload by its descriptor
        // (class#name(params)return), for a method whose other overloads are reached.
        var exact = e.getKey() + "#" + m;
        if (allow.containsKey(exact)) {
          used.add(exact);
          continue;
        }
        var entry = e.getKey() + "#" + m.substring(0, m.indexOf('('));
        if (allow.containsKey(entry)) {
          used.add(entry);
        } else {
          problems.add("UNREACHABLE METHOD " + e.getKey() + "#" + m);
        }
      }
    }
    for (var entry : allow.entrySet()) {
      if (entry.getValue().isBlank()) {
        problems.add("ALLOWLIST ENTRY WITHOUT A REASON " + entry.getKey());
      } else if (!used.contains(entry.getKey())) {
        problems.add("STALE ALLOWLIST ENTRY (reachable now, or names nothing) " + entry.getKey());
      }
    }
    System.out.printf(
        "reachability: %d library classes, %d surface classes, %d methods reached, %d allowlisted%n",
        libraryClasses.size(), surfaceClasses.size(), reached.size(), used.size());
    if (problems.isEmpty()) {
      System.out.println("reachability: every public library method is reached from a surface");
      return 0;
    }
    problems.forEach(System.out::println);
    System.out.printf(
        "reachability: %d problem(s). Reach the feature from a surface (server property and"
            + " /api/v1/config, CLI, MCP, adapter) with a test through that surface, delete it, or"
            + " allowlist it in %s with the reason it is library-only.%n",
        problems.size(), allowlistFile);
    return 1;
  }

  private boolean anyReached(String owner) {
    for (var k : reached) {
      if (k.owner().equals(owner)) {
        return true;
      }
    }
    return false;
  }

  private static boolean reportable(ClassModel model) {
    var name = model.thisClass().asInternalName();
    return model.flags().has(AccessFlag.PUBLIC)
        && !model.flags().has(AccessFlag.SYNTHETIC)
        && !name.endsWith("/package-info");
  }

  private static boolean reportable(ClassModel model, MethodModel m) {
    var name = m.methodName().stringValue();
    var desc = m.methodType().stringValue();
    if (!(m.flags().has(AccessFlag.PUBLIC) || m.flags().has(AccessFlag.PROTECTED))) {
      return false;
    }
    if (m.flags().has(AccessFlag.SYNTHETIC) || m.flags().has(AccessFlag.BRIDGE)) {
      return false;
    }
    if (name.equals("<clinit>") || name.startsWith("lambda$")) {
      return false;
    }
    if (name.equals("toString") || name.equals("hashCode") || name.equals("equals")) {
      return false;
    }
    var isEnum = model.flags().has(AccessFlag.ENUM);
    if (isEnum && (name.equals("values") || name.equals("valueOf"))) {
      return false;
    }
    // record component accessors are data, not features
    var isRecord =
        model.superclass().map(s -> s.asInternalName().equals("java/lang/Record")).orElse(false);
    if (isRecord && desc.startsWith("()") && recordComponents(model).contains(name)) {
      return false;
    }
    return true;
  }

  private static Set<String> recordComponents(ClassModel model) {
    var out = new HashSet<String>();
    model
        .findAttribute(java.lang.classfile.Attributes.record())
        .ifPresent(r -> r.components().forEach(c -> out.add(c.name().stringValue())));
    return out;
  }

  private static String dotted(String internal) {
    return internal.replace('/', '.');
  }

  /** {@code <class>[#<method>]  <reason>}; '#' comment lines and blank lines ignored. */
  private static Map<String, String> readAllowlist(Path file) throws IOException {
    var out = new LinkedHashMap<String, String>();
    if (!Files.exists(file)) {
      return out;
    }
    for (var raw : Files.readAllLines(file)) {
      var line = raw.strip();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      var split = line.split("\\s+", 2);
      out.put(split[0], split.length > 1 ? split[1].strip() : "");
    }
    return out;
  }
}
