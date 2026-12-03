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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.RuntimeVisibleAnnotationsAttribute;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The guard for the class of defect #157, #473 and #474 belong to: a server route that reaches the
 * memory without the caller's principal. Each was found one call site at a time; this test reads
 * the compiled bytecode of every route instead, so a new route, or a new call in an old one, is
 * checked the moment it is compiled.
 *
 * <p><b>What is enumerated.</b> Every handler method (any {@code @*Mapping}) of every
 * {@code @RestController} class in memory-server, read from the class files rather than from a
 * list, and asserted non-trivial so a broken enumeration cannot pass with nothing checked. From
 * each handler the call graph is followed through the adapter code a request runs: memory-server
 * itself, and memory-mcp, whose tool catalog {@code /memories/tools/{name}} serves (that is how
 * #157's {@code working_memory_add} reached the store over REST). Lambdas and method references are
 * followed from where they are created; a call on an adapter interface or an overridable method
 * follows every adapter override, so the graph over-approximates what a request runs.
 *
 * <p><b>What is refused</b>, at every call in that graph:
 *
 * <ul>
 *   <li>{@code unchecked-twin}: a call that names a segment ({@code MemoryScope}), or for the
 *       facade carries any memory model type, and passes no {@code Principal}, to a method whose
 *       class also declares a principal-taking method of the same name: the facade's {@code
 *       append}, {@code clearSession}, {@code session}, ..., or a server service's own pair such as
 *       {@code ConsolidationService.flush}. The unchecked form exists for in-process code that owns
 *       the segment; a route serves a caller who does not. A checked method delegating to its own
 *       unchecked twin after checking is not a finding.
 *   <li>{@code no-principal}: a facade call carrying a memory model type with no principal-taking
 *       form at all, so nothing about the caller can be checked on it.
 *   <li>{@code raw-store}: reaching past the facade's checks: a {@code MemoryStore}, {@code
 *       WorkingMemorySessions} or {@code SecuredMemoryStore} method called directly with a memory
 *       model type in its signature and no principal. Server-wide counters and settings (no model
 *       type) are not findings.
 *   <li>{@code subject-as-operator}: a route under {@code /api/v1/admin/} that mints a user or
 *       agent principal. An operator route acts as the operator it authenticated, never as the data
 *       subject it acts on (#474: erasure ran as {@code Principal.user(subjectId)}, so the
 *       principal-level check on erasure was satisfied by construction).
 * </ul>
 *
 * <p>Each finding that is correct has an entry in {@link #ALLOWED}: the route, the call, and why
 * the call cannot let a caller do what their principal forbids. An entry that no longer matches a
 * finding fails the test too, so the list cannot rot into a blanket exemption.
 */
class RoutePrincipalConformanceTest {

  private static final String SERVER = "com/integrallis/memory/server/";
  private static final String MCP = "com/integrallis/memory/mcp/";
  private static final String MEMORY = "com/integrallis/memory/facade/Memory";
  private static final String SCOPE = "Lcom/integrallis/memory/api/model/MemoryScope;";
  private static final String PRINCIPAL = "Lcom/integrallis/memory/api/security/Principal;";
  private static final String PRINCIPAL_CLASS = "com/integrallis/memory/api/security/Principal";
  private static final Set<String> RAW_OWNERS =
      Set.of(
          "com/integrallis/memory/core/MemoryStore",
          "com/integrallis/memory/core/WorkingMemorySessions",
          "com/integrallis/memory/security/SecuredMemoryStore");
  private static final String MODEL = "Lcom/integrallis/memory/api/model/";
  private static final Set<String> MAPPINGS =
      Set.of(
          "RequestMapping",
          "GetMapping",
          "PostMapping",
          "PutMapping",
          "DeleteMapping",
          "PatchMapping");

  /**
   * {@code route -> rule call} findings that are correct, each with the reason. The route is {@code
   * SimpleClassName#handler}; the call is {@code rule Owner#method}.
   */
  private static final Map<String, String> ALLOWED = allowed();

  private static Map<String, String> allowed() {
    var allowed = new TreeMap<String, String>();
    allowed.put(
        "ConfigController#config -> raw-store MemoryStore#constructionHistory",
        "the configuration report: the fingerprint of the construction a named segment was built"
            + " under, which describes the build, never a memory");
    allowed.put(
        "ConfigController#config -> raw-store MemoryStore#derivedSourcePolicy",
        "the configuration report: a server-wide policy value, no segment's data");
    allowed.put(
        "ErasureController#erase -> raw-store MemoryStore#records",
        "a dry run's count of what would go, after the erasure authority allowed the request; a"
            + " number, never a record");
    allowed.put(
        "MemoryApiController#createMemory -> raw-store MemoryStore#knownPredicates",
        "the segment's predicate vocabulary handed to fact extraction before the principal-checked"
            + " write; nothing is returned to the caller from it. Not isolated per agent: proposed"
            + " as its own issue (predicate names of another agent's private memories can shape an"
            + " agent's extracted claims)");
    allowed.put(
        "MemoryApiController#createMemory -> raw-store MemoryStore#requireEpoch",
        "compares the If-Erasure-Epoch the client sent with the segment's erasure counter (#340);"
            + " a refusal, never a read, and the write itself is principal-checked");
    allowed.put(
        "MemoryApiController#updateMemory -> raw-store MemoryStore#requireEpoch",
        "as for createMemory: the erasure-epoch precondition before a principal-checked update");
    allowed.put(
        "MemoryApiController#getMemory -> raw-store MemoryStore#erasureEpoch",
        "the segment's erasure counter for the Memory-Erasure-Epoch header (#340); a number");
    allowed.put(
        "MemoryApiController#searchMemories -> raw-store MemoryStore#erasureEpoch",
        "the segment's erasure counter for the Memory-Erasure-Epoch header (#340); a number");
    allowed.put(
        "SessionController#get -> raw-store MemoryStore#erasureEpoch",
        "the segment's erasure counter for the Memory-Erasure-Epoch header (#340), after the"
            + " principal-checked read of the session");
    allowed.put(
        "SessionController#append -> raw-store WorkingMemorySessions#update",
        "sets the server's token budget on the session the same request just appended to and read"
            + " through the principal-checked paths (#305); refused callers never reach it");
    return allowed;
  }

  @Test
  void noRouteReachesTheMemoryWithoutTheCallersPrincipal() {
    var graph = new Graph();
    var routes = graph.routes();
    assertThat(routes)
        .as("route handlers found in the compiled controllers")
        .hasSizeGreaterThanOrEqualTo(60);
    assertThat(routes.keySet().stream().map(r -> r.substring(0, r.indexOf('#'))).distinct())
        .as("controllers with a route")
        .contains(
            "MemoryApiController", "SessionController", "ErasureController", "AuditController");
    assertThat(
            routes.entrySet().stream().filter(e -> e.getValue().operator()).map(Map.Entry::getKey))
        .as("operator routes, under /api/v1/admin/")
        .contains("ErasureController#erase", "ErasureController#status");

    var findings = new TreeMap<String, String>();
    routes.forEach(
        (route, handler) ->
            graph
                .walk(handler)
                .findings()
                .forEach((call, where) -> findings.put(route + " -> " + call, where)));

    var unexplained = new ArrayList<String>();
    findings.forEach(
        (finding, where) -> {
          if (!ALLOWED.containsKey(finding)) {
            unexplained.add(finding + "   (in " + where + ")");
          }
        });
    var stale = new TreeSet<>(ALLOWED.keySet());
    stale.removeAll(findings.keySet());

    assertThat(unexplained)
        .as(
            "routes reaching the memory without the caller's principal; route the call through the"
                + " principal-taking path, or add it to ALLOWED with the reason it is safe")
        .isEmpty();
    assertThat(stale).as("ALLOWED entries that no longer match a finding; delete them").isEmpty();
  }

  /**
   * The walk reaches the tool catalog behind {@code /memories/tools/{name}}, which lives in
   * memory-mcp: the route #157's tools were reachable through. A walk that stopped at the
   * memory-server boundary would check none of it and pass.
   */
  @Test
  void theWalkFollowsTheToolRouteIntoTheMcpCatalog() {
    var graph = new Graph();
    var reached =
        graph.walk(graph.routes().get("MemoryApiController#callTool")).reached().stream()
            .map(MethodRef::toString)
            .toList();
    assertThat(reached).contains("MemoryTools#workingAdd", "MemoryTools#workingClear");
  }

  /**
   * The negative control: the defects this guard exists for, written as a route would write them,
   * are each found. {@link Bypass#workingMemory} is #157 (the unchecked facade forms), {@link
   * Bypass#consolidate} is #473 (a service's unchecked twin of a checked method), and {@link
   * Bypass#erase} on an operator route is #474 (acting as the data subject).
   */
  @Test
  void theDefectsThisGuardExistsForAreFound() {
    var graph = new Graph();
    var owner = Bypass.class.getName().replace('.', '/');
    var workingMemory =
        graph.walk(
            new Route(
                new MethodRef(
                    owner,
                    "workingMemory",
                    "(Lcom/integrallis/memory/facade/Memory;"
                        + SCOPE
                        + "Lcom/integrallis/memory/api/model/MemoryMessage;)V"),
                false));
    assertThat(workingMemory.findings())
        .containsKeys("unchecked-twin Memory#append", "unchecked-twin Memory#clearSession");

    var consolidate =
        graph.walk(new Route(new MethodRef(owner, "consolidate", "(" + SCOPE + ")V"), false));
    assertThat(consolidate.findings())
        .containsOnlyKeys("unchecked-twin RoutePrincipalConformanceTest$Bypass#flush");

    var checked =
        graph.walk(
            new Route(
                new MethodRef(owner, "flush", "(" + PRINCIPAL + SCOPE + ")Ljava/util/List;"),
                false));
    assertThat(checked.findings()).as("a checked method delegating to its twin").isEmpty();

    var erase =
        graph.walk(
            new Route(
                new MethodRef(
                    owner, "erase", "(Lcom/integrallis/memory/facade/Memory;" + SCOPE + ")V"),
                true));
    assertThat(erase.findings()).containsKey("subject-as-operator Principal#user");
  }

  /** The shapes of #157, #473 and #474, for the negative control. Never called. */
  @SuppressWarnings("unused")
  static final class Bypass {
    void workingMemory(
        com.integrallis.memory.facade.Memory memory,
        com.integrallis.memory.api.model.MemoryScope session,
        com.integrallis.memory.api.model.MemoryMessage turn) {
      memory.append(session, turn);
      memory.clearSession(session);
    }

    void consolidate(com.integrallis.memory.api.model.MemoryScope scope) {
      flush(scope);
    }

    List<String> flush(
        com.integrallis.memory.api.security.Principal who,
        com.integrallis.memory.api.model.MemoryScope scope) {
      java.util.Objects.requireNonNull(who);
      return flush(scope);
    }

    private List<String> flush(com.integrallis.memory.api.model.MemoryScope scope) {
      return List.of(scope.segmentKey());
    }

    void erase(
        com.integrallis.memory.facade.Memory memory,
        com.integrallis.memory.api.model.MemoryScope scope) {
      memory.erase(
          com.integrallis.memory.api.security.Principal.user(scope.scopeId(), scope.tenantId()),
          scope,
          "DSAR-1");
    }
  }

  /** A route handler, and whether it is an operator route (under {@code /api/v1/admin/}). */
  record Route(MethodRef handler, boolean operator) {}

  /** What a walk from one route found, and every method it reached. */
  record Walk(Map<String, String> findings, Set<MethodRef> reached) {}

  /** A method in some class: owner internal name, name, descriptor. */
  record MethodRef(String owner, String name, String descriptor) {
    @Override
    public String toString() {
      return simple(owner) + "#" + name;
    }
  }

  static String simple(String internalName) {
    var slash = internalName.lastIndexOf('/');
    return internalName.substring(slash + 1);
  }

  /** The adapter code's call graph, read lazily from class files on the test classpath. */
  static final class Graph {
    private final Map<String, Optional<ClassModel>> classes = new HashMap<>();
    private Map<String, Set<String>> subtypes;

    /** Every route handler: {@code Controller#method} to its route. */
    Map<String, Route> routes() {
      var routes = new TreeMap<String, Route>();
      for (var name : adapterClassNames()) {
        if (!name.startsWith(SERVER)) {
          continue;
        }
        var model = load(name).orElseThrow();
        if (!annotated(annotations(model), "RestController")) {
          continue;
        }
        var operator = basePath(model).startsWith("/api/v1/admin/");
        for (var method : model.methods()) {
          var annotations =
              method
                  .findAttribute(java.lang.classfile.Attributes.runtimeVisibleAnnotations())
                  .map(RuntimeVisibleAnnotationsAttribute::annotations)
                  .orElse(List.of());
          if (annotations.stream()
              .anyMatch(a -> MAPPINGS.contains(simple(internal(a.classSymbol()))))) {
            var ref =
                new MethodRef(
                    name, method.methodName().stringValue(), method.methodType().stringValue());
            var key = simple(name) + "#" + ref.name();
            // An overloaded handler name keeps both routes apart by descriptor.
            routes.put(
                routes.containsKey(key) ? key + ref.descriptor() : key, new Route(ref, operator));
          }
        }
      }
      return routes;
    }

    /**
     * What the route reaches that it should not ({@code rule Owner#method} to the method it is
     * called from), and every method it reaches.
     */
    Walk walk(Route route) {
      var operatorRoute = route.operator();
      var found = new LinkedHashMap<String, String>();
      var seen = new HashSet<MethodRef>();
      var queue = new ArrayDeque<MethodRef>();
      queue.add(route.handler());
      while (!queue.isEmpty()) {
        var at = queue.poll();
        if (!seen.add(at)) {
          continue;
        }
        var method = method(at);
        if (method.isEmpty()) {
          continue;
        }
        var code = method.get().code();
        if (code.isEmpty()) {
          continue;
        }
        for (var element : code.get()) {
          if (element instanceof InvokeInstruction call) {
            var callee =
                new MethodRef(
                    call.owner().asInternalName(),
                    call.name().stringValue(),
                    call.type().stringValue());
            check(at, callee, operatorRoute, found);
            if (adapter(callee.owner())) {
              queue.addAll(targets(callee));
            }
          } else if (element instanceof InvokeDynamicInstruction indy) {
            for (var argument : indy.bootstrapArgs()) {
              if (argument instanceof DirectMethodHandleDesc handle) {
                var callee =
                    new MethodRef(
                        internal(handle.owner()), handle.methodName(), handle.lookupDescriptor());
                check(at, callee, operatorRoute, found);
                if (adapter(callee.owner())) {
                  queue.addAll(targets(callee));
                }
              }
            }
          }
        }
      }
      return new Walk(found, seen);
    }

    private void check(
        MethodRef at, MethodRef callee, boolean operatorRoute, Map<String, String> found) {
      var params = parameters(callee.descriptor());
      var namesSegment = params.contains(SCOPE);
      var passesPrincipal = params.contains(PRINCIPAL);
      var touchesData = callee.descriptor().contains(MODEL);
      if (callee.owner().equals(MEMORY)) {
        if (touchesData && !passesPrincipal) {
          found.putIfAbsent(
              (hasCheckedTwin(callee) ? "unchecked-twin " : "no-principal ") + callee,
              at.toString());
        }
      } else if (RAW_OWNERS.contains(callee.owner())) {
        if (touchesData && !passesPrincipal) {
          found.putIfAbsent("raw-store " + callee, at.toString());
        }
      } else if (adapter(callee.owner())
          && namesSegment
          && !passesPrincipal
          && hasCheckedTwin(callee)
          && !(at.owner().equals(callee.owner())
              && at.name().equals(callee.name())
              && parameters(at.descriptor()).contains(PRINCIPAL))) {
        found.putIfAbsent("unchecked-twin " + callee, at.toString());
      }
      if (operatorRoute
          && callee.owner().equals(PRINCIPAL_CLASS)
          && (callee.name().equals("user") || callee.name().equals("agent"))) {
        found.putIfAbsent("subject-as-operator " + callee, at.toString());
      }
    }

    /** Whether the callee's class declares a same-named method that takes a principal. */
    private boolean hasCheckedTwin(MethodRef callee) {
      var owner = callee.owner();
      while (owner != null) {
        var model = load(owner);
        if (model.isEmpty()) {
          return false;
        }
        for (var method : model.get().methods()) {
          if (method.methodName().equalsString(callee.name())
              && parameters(method.methodType().stringValue()).contains(PRINCIPAL)) {
            return true;
          }
        }
        owner = model.get().superclass().map(c -> c.asInternalName()).orElse(null);
      }
      return false;
    }

    /** The declaration a call resolves to, plus every adapter override of it. */
    private List<MethodRef> targets(MethodRef callee) {
      var targets = new ArrayList<MethodRef>();
      declaring(callee).ifPresent(targets::add);
      for (var sub : subtypesOf(callee.owner())) {
        var override = new MethodRef(sub, callee.name(), callee.descriptor());
        if (method(override).isPresent()) {
          targets.add(override);
        }
      }
      return targets;
    }

    private Optional<MethodRef> declaring(MethodRef callee) {
      var owner = callee.owner();
      while (owner != null && adapter(owner)) {
        var candidate = new MethodRef(owner, callee.name(), callee.descriptor());
        if (method(candidate).isPresent()) {
          return Optional.of(candidate);
        }
        owner =
            load(owner).flatMap(ClassModel::superclass).map(c -> c.asInternalName()).orElse(null);
      }
      return Optional.empty();
    }

    private Set<String> subtypesOf(String owner) {
      if (subtypes == null) {
        subtypes = new HashMap<>();
        var direct = new HashMap<String, Set<String>>();
        for (var name : adapterClassNames()) {
          load(name)
              .ifPresent(
                  model -> {
                    model
                        .superclass()
                        .ifPresent(
                            s ->
                                direct
                                    .computeIfAbsent(s.asInternalName(), k -> new HashSet<>())
                                    .add(name));
                    model
                        .interfaces()
                        .forEach(
                            i ->
                                direct
                                    .computeIfAbsent(i.asInternalName(), k -> new HashSet<>())
                                    .add(name));
                  });
        }
        for (var root : direct.keySet()) {
          var all = new HashSet<String>();
          var queue = new ArrayDeque<>(direct.get(root));
          while (!queue.isEmpty()) {
            var next = queue.poll();
            if (all.add(next)) {
              queue.addAll(direct.getOrDefault(next, Set.of()));
            }
          }
          subtypes.put(root, all);
        }
      }
      return subtypes.getOrDefault(owner, Set.of());
    }

    private Optional<MethodModel> method(MethodRef ref) {
      return load(ref.owner())
          .flatMap(
              model ->
                  model.methods().stream()
                      .filter(
                          m ->
                              m.methodName().equalsString(ref.name())
                                  && m.methodType().equalsString(ref.descriptor()))
                      .findFirst());
    }

    private Optional<ClassModel> load(String internalName) {
      return classes.computeIfAbsent(
          internalName,
          name -> {
            try (InputStream in =
                RoutePrincipalConformanceTest.class
                    .getClassLoader()
                    .getResourceAsStream(name + ".class")) {
              return in == null
                  ? Optional.empty()
                  : Optional.of(ClassFile.of().parse(in.readAllBytes()));
            } catch (IOException e) {
              throw new UncheckedIOException(e);
            }
          });
    }

    /** Every class of memory-server and memory-mcp, from their class directories or jars. */
    private static List<String> adapterClassNames() {
      var names = new ArrayList<String>();
      for (var anchor :
          List.<Class<?>>of(
              MemoryServerApplication.class, com.integrallis.memory.mcp.MemoryTools.class)) {
        var prefix = anchor == MemoryServerApplication.class ? SERVER : MCP;
        try {
          var location =
              Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
          if (Files.isDirectory(location)) {
            try (Stream<Path> files = Files.walk(location)) {
              files
                  .filter(p -> p.toString().endsWith(".class"))
                  .map(p -> location.relativize(p).toString().replace('\\', '/'))
                  .map(p -> p.substring(0, p.length() - ".class".length()))
                  .filter(p -> p.startsWith(prefix))
                  .forEach(names::add);
            }
          } else {
            try (var jar = new JarFile(location.toFile())) {
              jar.stream()
                  .map(java.util.jar.JarEntry::getName)
                  .filter(n -> n.endsWith(".class") && n.startsWith(prefix))
                  .map(n -> n.substring(0, n.length() - ".class".length()))
                  .forEach(names::add);
            }
          }
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        } catch (URISyntaxException e) {
          throw new IllegalStateException(e);
        }
      }
      return names;
    }

    private static boolean adapter(String owner) {
      return owner.startsWith(SERVER) || owner.startsWith(MCP);
    }

    private static List<java.lang.classfile.Annotation> annotations(ClassModel model) {
      return model
          .findAttribute(java.lang.classfile.Attributes.runtimeVisibleAnnotations())
          .map(RuntimeVisibleAnnotationsAttribute::annotations)
          .orElse(List.of());
    }

    /** The class-level {@code @RequestMapping} path, with a trailing slash; empty without one. */
    private static String basePath(ClassModel model) {
      for (var annotation : annotations(model)) {
        if (!annotation
            .classSymbol()
            .descriptorString()
            .equals("Lorg/springframework/web/bind/annotation/RequestMapping;")) {
          continue;
        }
        for (var element : annotation.elements()) {
          var name = element.name().stringValue();
          if ((name.equals("value") || name.equals("path"))
              && element.value() instanceof java.lang.classfile.AnnotationValue.OfArray array
              && !array.values().isEmpty()
              && array.values().getFirst()
                  instanceof java.lang.classfile.AnnotationValue.OfString path) {
            return path.stringValue() + "/";
          }
        }
      }
      return "";
    }

    private static boolean annotated(
        List<java.lang.classfile.Annotation> annotations, String name) {
      return annotations.stream()
          .anyMatch(
              a ->
                  a.classSymbol()
                      .descriptorString()
                      .equals("Lorg/springframework/web/bind/annotation/" + name + ";"));
    }

    private static String internal(ClassDesc desc) {
      var d = desc.descriptorString();
      return d.startsWith("L") ? d.substring(1, d.length() - 1) : d;
    }

    private static List<String> parameters(String descriptor) {
      return MethodTypeDesc.ofDescriptor(descriptor).parameterList().stream()
          .map(ClassDesc::descriptorString)
          .toList();
    }
  }
}
