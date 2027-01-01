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
 * list, and asserted non-trivial so a broken enumeration cannot pass with nothing checked. A route
 * is an operator route when its class path and its own path together fall under {@code
 * /api/v1/admin/}. From each handler the call graph is followed through the adapter code a request
 * runs: memory-server itself, and memory-mcp, whose tool catalog {@code /memories/tools/{name}}
 * serves (that is how #157's {@code working_memory_add} reached the store over REST). Followed:
 * direct calls and every adapter override of them; lambdas and method references from where they
 * are created; every method of an adapter class the route instantiates (an anonymous {@code
 * Runnable} handed to an executor); every adapter implementation of a JDK or memory-api interface
 * method the route calls ({@code Supplier.get}, an SPI); and static helpers in memory-facade and
 * memory-api, so a helper one call away from a route is checked like the route (#489 re-review).
 * The graph over-approximates what a request runs.
 *
 * <p><b>What is refused</b>, at every call in that graph:
 *
 * <ul>
 *   <li>{@code unchecked-twin}: a call with no {@code Principal} to a method whose class also
 *       declares a principal-taking method of the same name: the facade's {@code append}, {@code
 *       clearSession}, {@code session}, ..., or a server service's own pair such as {@code
 *       ConsolidationService.flush}. A checked method delegating to its own unchecked twin after
 *       checking is not a finding.
 *   <li>{@code no-principal}: any call with no {@code Principal} into the facade or a store it
 *       holds or hands out ({@link #STORES}): its accessors ({@code engine()}, {@code secured()},
 *       {@code sessions()}, {@code dreaming()}), every method of those stores, and facade methods
 *       whatever their types ({@code erasureStatus(String, String)}).
 *   <li>{@code principal-constructed}: a {@code Principal} assembled with its constructor rather
 *       than the factories.
 *   <li>{@code subject-as-operator}: on an operator route, a user or agent principal from the
 *       factories or the constructor. An operator route acts as the operator it authenticated,
 *       never as the data subject it acts on (#474).
 *   <li>{@code forged-approval}: on an operator route, an {@code ErasureAuthority} approval built
 *       in the request, whose {@code principalFor} would act as whatever name was chosen.
 *   <li>{@code minted-principal}: on an operator route, any call into code outside the adapter that
 *       hands back a {@code Principal} or an approval (a helper, {@code principalFor}): where the
 *       operator's principal came from is the question, so each such call is keyed and justified.
 * </ul>
 *
 * <p>Each correct finding is in {@link #ALLOWED}, keyed on its call site (the calling method, the
 * callee's descriptor and the call's index in that method) with the reason it is safe. A second
 * call beside an allowed one is a new finding, and an entry that no longer matches one fails the
 * test, so the list cannot rot into a blanket exemption. A key leaves the route out on purpose: an
 * entry justifies what one call does, which is the same whichever route reaches it, and the failure
 * message names every route that reaches an unexplained site. Only the configuration report's
 * engine counters and store accessors are not findings ({@link #configReportCounter}).
 *
 * <p><b>What it cannot see</b> (limits, stated rather than hidden): reflection and method handles
 * built at run time; an implementation outside the adapter code reached through an interface (a
 * library calling back into a store); instance methods of classes outside the adapter code that are
 * neither the facade nor one of its stores (such a call is checked against the rules above, its
 * body is not walked).
 *
 * <p><b>Whose principal</b> (#458 S1): {@code request-principal} refuses, on any route that is not
 * an operator route, a {@code Principal} factory ({@code user}, {@code agent}, {@code service})
 * called anywhere but {@code RequestIdentity}, the resolver that builds a route's principal from
 * the credential's binding and narrows the request's fields against it. A route minting its
 * principal from what the request names is therefore found the moment it is compiled; the few
 * principals that are credential-bound some other way (a trust credential's reviewer or verifier, a
 * structured account, the consolidation job's own) are keyed in {@link #ALLOWED} with that reason.
 * That every acting route reaches the resolver at all is {@link
 * #routesThatActForACallerReachTheResolver}.
 */
class RoutePrincipalConformanceTest {

  private static final String SERVER = "com/integrallis/memory/server/";
  private static final String MCP = "com/integrallis/memory/mcp/";

  /** The negative-control routes ({@code AdminRouteFixture}), walked as adapter code. */
  private static final String FIXTURE = "com/integrallis/memory/guardfixture/";

  private static final String MEMORY = "com/integrallis/memory/facade/Memory";
  private static final String SCOPE = "Lcom/integrallis/memory/api/model/MemoryScope;";
  private static final String PRINCIPAL = "Lcom/integrallis/memory/api/security/Principal;";
  private static final String PRINCIPAL_CLASS = "com/integrallis/memory/api/security/Principal";
  private static final String OPERATOR = "/api/v1/admin/";

  /**
   * The one place a route's principal is made (#458 S1): from the credential's binding, with the
   * request's fields narrowed against it. Any other factory call on a route is a finding.
   */
  private static final String RESOLVER = SERVER + "access/RequestIdentity";

  /**
   * The tool catalog's asserted callers (#458 S1, review of #586): {@code ToolCallers.ASSERTED}
   * names whoever a call's fields say. MCP stdio binds it to the process's user; on a server route
   * it would serve the request's {@code userId} and {@code agentId} as the principal, so a route
   * that wires it, or the {@code MemoryResources}/{@code MemoryTools} constructors that default to
   * it, is a finding. The walk follows every {@code ToolCallers} implementation, so the entry
   * allowing {@code ToolCallers$Asserted#principal} cannot tell a route that wires it apart from
   * one that does not; this rule does, at the wiring.
   */
  private static final String TOOL_CALLERS_CLASS = MCP + "ToolCallers";

  /** The constructors that default to {@code ToolCallers.ASSERTED}. */
  private static final Set<String> ASSERTED_CONSTRUCTORS =
      Set.of(
          MCP + "MemoryResources(Lcom/integrallis/memory/facade/Memory;Ljava/lang/String;)V",
          MCP + "MemoryTools(Lcom/integrallis/memory/facade/Memory;Ljava/lang/String;)V",
          MCP
              + "MemoryTools(Lcom/integrallis/memory/facade/Memory;Ljava/lang/String;"
              + "Ljava/time/Clock;)V");

  /** Where {@code ToolCallers.ASSERTED} is defined and the constructors that default to it. */
  private static final Set<String> ASSERTED_HOMES =
      Set.of(TOOL_CALLERS_CLASS, MCP + "MemoryResources", MCP + "MemoryTools");

  /** The {@code Principal} factories, each of which names whoever its arguments say. */
  private static final Set<String> FACTORIES = Set.of("user", "agent", "service");

  private static final String APPROVAL =
      "com/integrallis/memory/api/erasure/ErasureAuthority$Decision$Allowed";

  /**
   * The facade and every store it holds or hands out: the facade's accessors ({@code engine()},
   * {@code secured()}, {@code sessions()}, {@code dreaming()}, {@code erasurePurge()}) return
   * these, so a call on what they return is checked as a call on the store.
   */
  private static final Set<String> STORES =
      Set.of(
          MEMORY,
          "com/integrallis/memory/core/MemoryStore",
          "com/integrallis/memory/core/WorkingMemorySessions",
          "com/integrallis/memory/core/dreaming/DreamCadence",
          "com/integrallis/memory/security/SecuredMemoryStore",
          "com/integrallis/memory/security/Attachments",
          "com/integrallis/memory/facade/ErasurePurge",
          "com/integrallis/memory/facade/ProposalReview",
          // Every tenant's erasure certificates (#497), handed out by MemoryStore#erasureLedger.
          "com/integrallis/memory/api/erasure/ErasureLedger");

  /** Owners every class extends: following their overrides would walk every class. */
  private static final Set<String> UNIVERSAL =
      Set.of("java/lang/Object", "java/lang/Record", "java/lang/Enum");

  private static final Set<String> MAPPINGS =
      Set.of(
          "RequestMapping",
          "GetMapping",
          "PostMapping",
          "PutMapping",
          "DeleteMapping",
          "PatchMapping");

  /**
   * Findings that are correct, each with the reason. A key is one call site: {@code rule
   * Owner#method(descriptor) at Caller#method#n}, the n-th call of that method in that caller, so a
   * second call of the same method beside an allowed one is a new finding. Descriptors are
   * shortened ({@code Lcom/integrallis/memory/} to {@code L}).
   */
  private static final Map<String, String> ALLOWED = allowed();

  private static final String EPOCH =
      "the segment's erasure counter (#340): a number for the Memory-Erasure-Epoch header or the"
          + " If-Erasure-Epoch precondition, never a record; the read or write beside it is"
          + " principal-checked";
  private static final String CONFIG_GETTER =
      "the configuration report: a server-wide counter, setting or policy description, reported as"
          + " a number or a setting; reads no record, names no segment (an isolation grant names"
          + " agent ids from the server's own configuration) and takes nothing from the request";
  private static final String STALE_MARK =
      "the read-time staleness setting (#58, memory.server.retrieval.exclude-stale): server-wide"
          + " configuration that decides whether a record the route already read through the"
          + " principal-checked path is marked stale; reads no record and names no segment";
  private static final String CURRENT_VERSION_PAGE =
      "the read-time coupling setting (#520, memory.server.retrieval.append-current-version):"
          + " server-wide configuration that decides whether the search route keeps the current"
          + " records a principal-checked recall appended out of its page; reads no record and"
          + " names no segment";
  private static final String TYPES =
      "the server's memory-type registry: configuration, the same for every caller";
  private static final String ISOLATION =
      "the server's isolation policy (agentPrivate), read to pick the consolidation tier's own"
          + " principal; configuration, no segment's data";
  private static final String RESOLVER_PRINCIPAL =
      "the credential's own principal (#458 S1), assembled in the resolver from the CallerBinding"
          + " ApiTokenFilter resolved from the presented credential: id, type and clearance from the"
          + " principals file, never the request; actsFor is the partition the request named, after"
          + " requirePartition checked it against the credential's partitions";
  private static final String TOOL_CALLERS =
      "MCP stdio's asserted callers (ToolCallers.ASSERTED: the stdio server binds one user with"
          + " --user and refuses a call naming another). On the server's HTTP routes the catalog and"
          + " the projection are built with RequestIdentity.TOOLS (MemoryServerConfig#memoryTools,"
          + " ProjectionController), so this override is reached only because the walk follows every"
          + " implementation of the interface";
  private static final String CONSOLIDATION_TIER =
      "the consolidation tier's own principal (#473): the server's job writes a summary as itself,"
          + " an agent id from the server's isolation configuration or 'consolidation', in the"
          + " segment the caller's own principal already reached; nothing from the request names it";
  private static final String STRUCTURED =
      "a configured structured/guarded/CANTOR account's principal, built from the account the"
          + " route's own bearer credential matched (RouteCredentials): credential-bound, the one"
          + " identity the server authenticates per caller today";

  private static Map<String, String> allowed() {
    var allowed = new TreeMap<String, String>();
    for (var site :
        List.of(
            "ConfigController#config#1",
            "ConfigController#config#2",
            "MemoryApiController#packedContext#1")) {
      allowed.put(
          "no-principal Memory#contextSlices()Ljava/util/Optional; at " + site,
          "Immutable server-wide slice policy only: version, type mapping, shares and overflow order. No records or principal-specific data; packing still uses the principal-taking facade path.");
    }
    for (var site :
        List.of(
            "ConfigController#config#1",
            "MemoryApiController#tieredContext#1",
            "MemoryTools#lambda$context$0#1")) {
      allowed.put(
          "no-principal Memory#contextTiers()Lapi/packing/ContextTiers; at " + site,
          "Immutable server-wide tier switches only; no record, scope, grant or caller data. Actual context and expansion use principal-taking facade methods.");
    }
    allowed.put(
        "no-principal Memory#contextWindowLimits()Lfacade/Memory$ContextWindowLimits; at ConfigController#config#1",
        "Configured maximum and TTL only; never active window IDs, counts, hashes or principals.");
    allowed.put(
        "unchecked-twin Memory#recall(Ljava/util/SequencedMap;Ljava/lang/String;ILapi/query/MemoryFilter;Z)Ljava/util/List; at MemoryApiController#search#1",
        "explicit multi-partition recall (#476): recallCallers resolves every named partition's"
            + " principal through RequestIdentity before any retrieval; the map overload delegates"
            + " to SecuredMemoryStore and each queried partition's principal-taking recall. Real"
            + " credential HTTP tests enforce membership, revocation and refusal before touch");
    var partitionsOf =
        "the forget across partitions (#460) lists the tenant's partition ids to visit; each is"
            + " gated through RequestIdentity.principal (allowlist, then membership) before anything"
            + " of it is read, and one the credential does not reach is skipped, never named";
    allowed.put(
        "no-principal Memory#engine()Lcore/MemoryStore; at ForgetController#partitionsOf#1",
        partitionsOf);
    allowed.put(
        "no-principal MemoryStore#segments()Ljava/util/List; at ForgetController#partitionsOf#1",
        partitionsOf);
    var eventPartitions =
        "multi-partition event preview (#461) enumerates tenant partition ids only; every selected"
            + " partition passes RequestIdentity.principal and the secured event preview before any"
            + " records are reported. Wildcard excludes inaccessible partitions without naming them";
    allowed.put(
        "no-principal Memory#engine()Lcore/MemoryStore; at MultiEventController#callers#1",
        eventPartitions);
    allowed.put(
        "no-principal MemoryStore#segments()Ljava/util/List; at MultiEventController#callers#1",
        eventPartitions);
    allowed.put(
        "no-principal Memory#previewEvent(Ljava/util/Map;Lapi/temporal/InvalidationEvent;)Lapi/temporal/EventPreview; at MultiEventController#preview#1",
        "the map carries a RequestIdentity.principal for every selected partition (#461); the"
            + " facade checks each through SecuredMemoryStore.previewEvent, including record WRITE"
            + " permission, read-only attachments and agent isolation. No caller is omitted");
    allowed.put(
        "unchecked-twin Memory#applyEvent(Ljava/util/Map;Lapi/temporal/EventPreview;)Ljava/util/Map; at MultiEventController#apply#1",
        "the map carries freshly resolved RequestIdentity principals for exactly the partitions"
            + " of a host-retained, caller-bound preview (#461). The facade preflights every"
            + " principal and state under one write lock before closing any claim");
    allowed.put(
        "no-principal Memory#engine()Lcore/MemoryStore; at MemoryApiController#quotaBeforeDuplicates#1",
        "quota accounting only, after principal-taking admission returned an exact duplicate;"
            + " reads no record and writes only the quota counter (#698)");
    allowed.put(
        "no-principal MemoryStore#countDuplicateAgainstQuota(Lapi/admission/AdmissionDecision$ExactDuplicate;)Lapi/admission/AdmissionDecision; at MemoryApiController#quotaBeforeDuplicates#1",
        "charges the same quota as new text for an already-authorized duplicate; reads no record,"
            + " and an ingest-only caller receives only the generic status/body (#698)");
    allowed.put(
        "no-principal Memory#secured()Lsecurity/SecuredMemoryStore; at MemoryApiController#putClaim#1",
        "secret redaction of a stated claim's subject and predicate before they are keyed (#463,"
            + " review of #591): rewrites the caller's own text, reads no memory");
    allowed.put(
        "no-principal Memory#secured()Lsecurity/SecuredMemoryStore; at MemoryApiController#putClaim#2",
        "secret redaction of a stated claim's subject and predicate before they are keyed (#463,"
            + " review of #591): rewrites the caller's own text, reads no memory");
    allowed.put(
        "no-principal SecuredMemoryStore#redactAndCount(Ljava/lang/String;)Ljava/lang/String; at MemoryApiController#putClaim#1",
        "secret redaction of a stated claim's subject and predicate before they are keyed (#463,"
            + " review of #591): rewrites the caller's own text, reads no memory");
    allowed.put(
        "no-principal SecuredMemoryStore#redactAndCount(Ljava/lang/String;)Ljava/lang/String; at MemoryApiController#putClaim#2",
        "secret redaction of a stated claim's subject and predicate before they are keyed (#463,"
            + " review of #591): rewrites the caller's own text, reads no memory");
    allowed.put(
        "no-principal MemoryStore#constructionHistory(Lapi/model/MemoryScope;)Ljava/util/List;"
            + " at ConfigController#config#1",
        "the configuration report: the fingerprint of the construction a named segment was built"
            + " under, which describes the build, never a memory");
    for (var counter :
        java.util.List.of(
            "trunkEmbeddingRetries",
            "trunkEmbeddingLockFallbacks",
            "trunkRebuildDeferrals",
            "trunkRebuildForcedAnchors")) {
      allowed.put(
          "no-principal Memory#" + counter + "()J at ConfigController#config#1",
          "the configuration report: a server-wide count of optimistic trunk preparations (#656);"
              + " a number, reads no memory and names no segment");
    }
    allowed.put(
        "no-principal Memory#recallPolicyVersion()Ljava/lang/String; at ConfigController#config#1",
        "the configuration report: the digest of the server-wide recall policy (retrieval settings,"
            + " isolation policy, validator id) a recall manifest records (#519); reads no memory");
    allowed.put(
        "no-principal MemoryStore#derivedSourcePolicy()Lapi/model/DerivedSourcePolicy;"
            + " at ConfigController#config#1",
        "the configuration report: a server-wide policy value");
    allowed.put(
        "no-principal MemoryStore#describeDerivedCascade(Lapi/model/DerivedSourcePolicy;)"
            + "Ljava/lang/String; at ConfigController#config#1",
        "the configuration report: a static description of the server-wide policy's cascade"
            + " (#554), which reads no memory");
    allowed.put(
        "no-principal Memory#engine()Lcore/MemoryStore; at ErasureController#erase#1",
        "the dry run's count, below");
    allowed.put(
        "no-principal MemoryStore#records(Lapi/model/MemoryScope;)Ljava/util/List;"
            + " at ErasureController#erase#1",
        "a dry run's count of what would go, after the erasure authority allowed the request with"
            + " a credential; a number, never a record");
    allowed.put(
        "no-principal Memory#durableStorage()Ljava/util/Optional; at ErasureController#putPurge#1",
        "whether an object-store floor holds the erasure ledger: deployment state, after the"
            + " authority allowed the request");
    allowed.put(
        "no-principal Memory#erasureStatus(Ljava/lang/String;Ljava/lang/String;)Ljava/util/Optional;"
            + " at ErasureController#status#1",
        "read only after the erasure authority allowed the caller (who presented a credential)"
            + " for the named segment, and filtered to that segment");
    allowed.put(
        "no-principal Memory#engine()Lcore/MemoryStore; at MemoryApiController#createMemory#1",
        EPOCH);
    allowed.put(
        "no-principal MemoryStore#requireEpoch(Lapi/model/MemoryScope;J)V"
            + " at MemoryApiController#createMemory#1",
        EPOCH);
    allowed.put(
        "no-principal Memory#engine()Lcore/MemoryStore; at MemoryApiController#updateMemory#1",
        EPOCH);
    allowed.put(
        "no-principal MemoryStore#requireEpoch(Lapi/model/MemoryScope;J)V"
            + " at MemoryApiController#updateMemory#1",
        EPOCH);
    allowed.put(
        "no-principal Memory#engine()Lcore/MemoryStore; at MemoryApiController#epochOf#1", EPOCH);
    allowed.put(
        "no-principal MemoryStore#erasureEpoch(Lapi/model/MemoryScope;)J"
            + " at MemoryApiController#epochOf#1",
        EPOCH);
    allowed.put("no-principal Memory#engine()Lcore/MemoryStore; at SessionController#get#1", EPOCH);
    allowed.put(
        "no-principal MemoryStore#erasureEpoch(Lapi/model/MemoryScope;)J at SessionController#get#1",
        EPOCH);
    allowed.put(
        "no-principal Memory#engine()Lcore/MemoryStore; at MemoryApiController#walk#1",
        "the claim graph is assembled from the engine, and every walked claim is filtered through"
            + " SecuredMemoryStore.mayRead for the caller before it is served (PR #451)");
    allowed.put(
        "no-principal Memory#secured()Lsecurity/SecuredMemoryStore;"
            + " at MemoryApiController#lambda$walk$0#1",
        "the mayRead filter itself, called with the caller's principal");
    allowed.put(
        "no-principal Memory#admissionSettings()Lapi/admission/AdmissionSettings;"
            + " at MemoryApiController#keepSource#1",
        "the server's admission thresholds, configuration; the write is principal-checked");
    allowed.put(
        "no-principal Memory#admissionSettings()Lapi/admission/AdmissionSettings;"
            + " at MemoryApiController#keepSource#2",
        "the server's admission thresholds, configuration; the write is principal-checked");
    allowed.put(
        "no-principal Memory#secured()Lsecurity/SecuredMemoryStore; at ConsolidationService#tier#1",
        ISOLATION);
    allowed.put(
        "no-principal SecuredMemoryStore#isolation()Lapi/security/IsolationPolicy;"
            + " at ConsolidationService#tier#1",
        ISOLATION);
    allowed.put(
        "no-principal Memory#sessions()Lcore/WorkingMemorySessions; at SessionController#append#1",
        "the budget update below");
    allowed.put(
        "no-principal WorkingMemorySessions#update(Lapi/model/MemoryScope;Ljava/time/Instant;"
            + "Ljava/util/function/UnaryOperator;)Ljava/util/Optional; at SessionController#append#1",
        "sets the server's token budget on the session the same request just appended to and read"
            + " through the principal-checked paths (#305); refused callers never reach it");
    allowed.put(
        "no-principal Memory#secured()Lsecurity/SecuredMemoryStore; at MemoryResources#list#1",
        "the attachment lookup below");
    allowed.put(
        "no-principal SecuredMemoryStore#attachments()Lsecurity/Attachments;"
            + " at MemoryResources#list#1",
        "reads the caller's own mode (Attachments.modeFor with the caller's principal) to label"
            + " the projection read-only");
    for (var site :
        List.of(
            "MemoryTools#knownType#1",
            "MemoryTools#knownType#2",
            "MemoryTools#lambda$listTypes$0#1",
            "MemoryTools#lambda$search$0#1")) {
      allowed.put("no-principal Memory#types()Lcore/types/TypeRegistry; at " + site, TYPES);
    }
    allowed.put(
        "principal-constructed Principal#<init>(Ljava/lang/String;Lapi/security/PrincipalType;"
            + "Ljava/lang/String;Ljava/util/Set;Lapi/security/Sensitivity;)V"
            + " at StructuredServerSettings$Account#principal#1",
        STRUCTURED);
    allowed.put(
        "principal-constructed Principal#<init>(Ljava/lang/String;Lapi/security/PrincipalType;"
            + "Ljava/lang/String;Ljava/util/Set;Lapi/security/Sensitivity;)V"
            + " at RequestIdentity#unattributed#1",
        RESOLVER_PRINCIPAL);
    for (var lambda :
        List.of("ConsolidationService#lambda$build$1#1", "ConsolidationService#lambda$build$2#1")) {
      allowed.put(
          "request-principal Principal#agent(Ljava/lang/String;Ljava/lang/String;"
              + "Ljava/lang/String;)Lapi/security/Principal; at "
              + lambda,
          CONSOLIDATION_TIER);
    }
    allowed.put(
        "request-principal Principal#agent(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)"
            + "Lapi/security/Principal; at ToolCallers$Asserted#principal#1",
        TOOL_CALLERS);
    allowed.put(
        "request-principal Principal#user(Ljava/lang/String;Ljava/lang/String;)"
            + "Lapi/security/Principal; at ToolCallers$Asserted#principal#1",
        TOOL_CALLERS);
    allowed.put(
        "request-principal Principal#service(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)"
            + "Lapi/security/Principal; at AuditController#verify#1",
        "the verifier its X-Trust-Credential resolved (TrustCredentials.verifier, #504 review):"
            + " credential-bound, and the bearer credential's tenant and partition are checked first"
            + " (#458 S1)");
    allowed.put(
        "request-principal Principal#service(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)"
            + "Lapi/security/Principal; at ReviewController#lambda$resolve$0#1",
        "the reviewer its X-Trust-Credential resolved (TrustCredentials.reviewer, #518):"
            + " credential-bound, and the bearer credential's tenant and partition are checked first"
            + " (#458 S1)");
    // The configuration report's server-wide readings, each keyed on its call site (re-review of
    // #489: only MemoryStore counters and store accessors are filtered; everything else is listed).
    for (var entry :
        List.of(
            Map.entry(
                "no-principal Attachments#persisted()Z at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal SecuredMemoryStore#secretRedaction()Z at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal SecuredMemoryStore#secretsRedacted()J at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal DreamCadence#dreamDescription()Ljava/lang/String; at ConfigController#putDreaming#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal DreamCadence#dreamStages()Ljava/util/Optional; at ConfigController#putDreaming#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal DreamCadence#failures()J at ConfigController#putDreaming#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal DreamCadence#fired(Lcore/dreaming/DreamCadence$Cause;)J at ConfigController#putDreaming#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal DreamCadence#lastFailure()Ljava/util/Optional; at ConfigController#putDreaming#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal DreamCadence#lastRun()Ljava/util/Optional; at ConfigController#putDreaming#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal DreamCadence#nextDue()Ljava/util/Optional; at ConfigController#putDreaming#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal DreamCadence#proposalsDropped()J at ConfigController#putDreaming#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal DreamCadence#proposalsHeld()I at ConfigController#putDreaming#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal DreamCadence#runs()J at ConfigController#putDreaming#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal DreamCadence#triggers()Lcore/dreaming/DreamTriggers; at ConfigController#putDreaming#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal ErasurePurge#entries()Ljava/util/List; at ConfigController#config#1",
                "the configuration report: the size of the erasure ledger, a number; no entry is reported"),
            Map.entry(
                "no-principal ErasurePurge#passes()J at ConfigController#config#1", CONFIG_GETTER),
            Map.entry(
                "no-principal ErasurePurge#pending()Ljava/util/List; at ConfigController#config#1",
                "the configuration report: how many erasures await the purge pass, a number; no entry is reported"),
            Map.entry(
                "no-principal Memory#admissionSettings()Lapi/admission/AdmissionSettings; at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal Memory#durableStorage()Ljava/util/Optional; at ConfigController#putStorage#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal Memory#followOnDerivationsDroppedByErasure()J at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal ErasurePurge#guardFailures()J at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal Memory#longTexts()Lcore/WindowedEmbedder$Stats; at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal Memory#sessionDiscards()Lcore/WorkingMemorySessions$Discards; at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal Memory#taskOutcomeGate()Z at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal Memory#projectionPolicy()Lcore/projection/ProjectionPolicy; at ConfigController#config#1",
                "the configuration report reads only the installed entry/token limits and tokenizer identity; no record, projection text or tokenizer execution is exposed"),
            Map.entry(
                "no-principal Memory#tierDerivationsDroppedByErasure()J at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal Memory#tornBytesDropped()Ljava/util/Map; at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal SecuredMemoryStore#attachments()Lsecurity/Attachments; at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal SecuredMemoryStore#attachments()Lsecurity/Attachments; at ConfigController#config#2",
                CONFIG_GETTER),
            Map.entry(
                "no-principal SecuredMemoryStore#isolation()Lapi/security/IsolationPolicy; at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal SecuredMemoryStore#recallWithheldByClearance()J at ConfigController#config#1",
                CONFIG_GETTER),
            Map.entry(
                "no-principal SecuredMemoryStore#validator()Ljava/util/Optional; at ConfigController#config#1",
                CONFIG_GETTER))) {
      allowed.put(entry.getKey(), entry.getValue());
    }
    allowed.put(
        "no-principal Attachments#count()I at ConfigController#config#1",
        "the configuration report: how many attachments the server holds, naming nobody (owner"
            + " decision, #489 review)");
    // #497: configuration-report reads the tightened filter no longer drops, each one site.
    allowed.put(
        "no-principal ErasureLedger#oldestDeadline()Ljava/util/Optional; at ConfigController#config#1",
        "the configuration report: the earliest purge deadline among recorded erasures, an instant;"
            + " no certificate, segment or subject is reported");
    allowed.put(
        "no-principal MemoryStore#admissionQuota()Lapi/admission/AdmissionQuota; at AdmissionWiring#report#1",
        "the configuration report: the installed admission quota, reported as its description, a"
            + " server-wide setting");
    allowed.put(
        "no-principal MemoryStore#gateTimeout()Ljava/time/Duration; at AdmissionWiring#report#1",
        "the configuration report: the decision gate's timeout, a server-wide duration setting");
    allowed.put(
        "no-principal MemoryStore#construction()Ljava/util/Optional; at ConfigController#config#1",
        "the configuration report: the construction new admissions are built under (#55), a"
            + " server-wide setting reported as its fingerprint and flat keys");
    allowed.put(
        "no-principal MemoryStore#constructionCensus()Ljava/util/Map; at ConfigController#config#1",
        "the configuration report: how many segments were last built under each construction"
            + " fingerprint (#55), counts keyed by fingerprint; names no segment");
    allowed.put(
        "no-principal MemoryStore#intentClassifier()Ljava/util/Optional; at ConfigController#config#1",
        "the configuration report: the installed intent gate, reported as heuristic, its class"
            + " name or off");
    allowed.put(
        "no-principal MemoryStore#writePolicies()Lapi/admission/WritePolicies; at ConfigController#config#1",
        "the configuration report: the default write policy, reported as its description, and how"
            + " many segments override it, a count; no overriding segment is named (#499 review:"
            + " WritePolicies.describe() names each one, so it is not reported)");
    allowed.put(
        "no-principal MemoryStore#writePolicies()Lapi/admission/WritePolicies; at ConfigController#config#2",
        "the configuration report: whether the server-wide default write policy admits IMPORT, a"
            + " yes or no");
    allowed.put(
        "minted-principal ErasureAuthority$Decision$Allowed#principalFor(Lapi/model/MemoryScope;)"
            + "Lapi/security/Principal; at ErasureController#erase#1",
        "the erasure's principal: the approver of an Allowed that ErasureAuthority.decide returned"
            + " from the installed authority, after the credential check (#474); a forged approval"
            + " on this route is its own finding");
    for (var site : java.util.List.of(1, 2)) {
      allowed.put(
          "minted-principal ErasureAuthority$Decision$Allowed#principalFor(Lapi/model/MemoryScope;)"
              + "Lapi/security/Principal; at ErasureController#selectedRecords#"
              + site,
          "selected-record preview/deletion uses the installed authority's credential-checked"
              + " Allowed, never a caller-supplied issuer; AuthorErasureHttpTest covers refusals"
              + " and the authority-stamped certificate, and forged approvals remain findings");
    }
    // #58: whether to mark records stale. A server-wide setting (exclude-stale), read to render a
    // record the route already read through the principal-checked path; reads no record itself.
    for (var site :
        java.util.List.of(
            "MemoryApiController#toResponse#1",
            "RecordController#render#1",
            "TaskController#begin#1")) {
      allowed.put("no-principal Memory#engine()Lcore/MemoryStore; at " + site, STALE_MARK);
      allowed.put("no-principal MemoryStore#excludeStale()Z at " + site, STALE_MARK);
    }
    // #520: whether the search page sets aside appended current versions; read beside records the
    // route already recalled through the principal-checked path.
    allowed.put(
        "no-principal Memory#engine()Lcore/MemoryStore; at MemoryApiController#search#1",
        CURRENT_VERSION_PAGE);
    allowed.put(
        "no-principal MemoryStore#appendCurrentVersion()Z at MemoryApiController#search#1",
        CURRENT_VERSION_PAGE);
    // #612: MCP memory_get marks the record it already read through Memory.get, as the caller,
    // by the same server-wide setting.
    allowed.put(
        "no-principal Memory#engine()Lcore/MemoryStore; at MemoryTools#renderRead#1", STALE_MARK);
    allowed.put("no-principal MemoryStore#excludeStale()Z at MemoryTools#renderRead#1", STALE_MARK);
    return allowed;
  }

  /**
   * The configuration report ({@code GET /api/v1/config}) reads dozens of server-wide counters and
   * settings off the engine. Its calls whose signature carries no segment and no memory model type
   * are not findings; any that names a segment or carries a record is, and is keyed above.
   */
  private static final String CONFIG_REPORT = "ConfigController#config";

  /**
   * Whether a finding reached only from the configuration report is one of the engine's counters or
   * settings: a {@code MemoryStore} accessor that takes no argument and returns a primitive, a
   * {@code String}, a {@code Map<String, String>} or an {@code Optional<String>}; or a {@code
   * MemoryStore} or facade accessor that takes no argument and only hands out a store (every call
   * on that store is checked in turn). Any other facade or store call, whatever it takes or
   * returns, is a finding to key above: re-review of #489, {@code memory.erasureStatus(ns, user)}
   * added to the report leaked another segment's certificate; and #497, a filter that dropped every
   * {@code MemoryStore} call without a memory model type let {@code vectorOf(id)} (any record's
   * embedding), {@code applyPredicateConsolidation(...)} (a write) and the erasure ledger's
   * accessor through.
   */
  static boolean configReportCounter(String site) {
    if (!site.startsWith("no-principal ")) {
      return false;
    }
    var call = site.substring("no-principal ".length(), site.indexOf(" at "));
    var open = call.indexOf('(');
    if (!call.startsWith("()", open)) {
      return false;
    }
    var returned = call.substring(open + 2);
    var handsOutAStore =
        STORES.stream()
            .anyMatch(
                store -> returned.equals("L" + store.replace("com/integrallis/memory/", "") + ";"));
    if (call.startsWith("Memory#")) {
      return handsOutAStore;
    }
    if (!call.startsWith("MemoryStore#")) {
      return false;
    }
    if (handsOutAStore
        || (returned.length() == 1 && "ZBCSIJFD".contains(returned))
        || returned.equals("Ljava/lang/String;")) {
      return true;
    }
    if (returned.equals("Ljava/util/Map;") || returned.equals("Ljava/util/Optional;")) {
      var name = call.substring("MemoryStore#".length(), open);
      var generic = memoryStoreSignature(name, call.substring(open)).orElse("");
      return generic.equals("()Ljava/util/Map<Ljava/lang/String;Ljava/lang/String;>;")
          || generic.equals("()Ljava/util/Optional<Ljava/lang/String;>;");
    }
    return false;
  }

  /** The generic signature of a {@code MemoryStore} method, read from its class file. */
  private static Optional<String> memoryStoreSignature(String name, String descriptor) {
    try (InputStream in =
        RoutePrincipalConformanceTest.class
            .getClassLoader()
            .getResourceAsStream("com/integrallis/memory/core/MemoryStore.class")) {
      var model = ClassFile.of().parse(in.readAllBytes());
      return model.methods().stream()
          .filter(m -> m.methodName().equalsString(name) && m.methodType().equalsString(descriptor))
          .findFirst()
          .flatMap(m -> m.findAttribute(java.lang.classfile.Attributes.signature()))
          .map(signature -> signature.signature().stringValue());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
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

    // One call site, every route that reaches it.
    var findings = new TreeMap<String, Set<String>>();
    routes.forEach(
        (route, handler) ->
            graph
                .walk(handler)
                .findings()
                .keySet()
                .forEach(site -> findings.computeIfAbsent(site, k -> new TreeSet<>()).add(route)));
    findings
        .entrySet()
        .removeIf(
            e -> e.getValue().equals(Set.of(CONFIG_REPORT)) && configReportCounter(e.getKey()));

    var unexplained = new ArrayList<String>();
    findings.forEach(
        (site, from) -> {
          if (!ALLOWED.containsKey(site)) {
            unexplained.add(site + "   (from " + from + ")");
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
   * The resolver is on the path of every route that acts for a caller (#458 S1): a walk from the
   * memories, sessions, records and tool routes reaches {@code RequestIdentity}, so the rule above
   * is checking routes that do go through it rather than passing because nothing does.
   */
  @Test
  void routesThatActForACallerReachTheResolver() {
    var graph = new Graph();
    var routes = graph.routes();
    for (var route :
        List.of(
            "MemoryApiController#createMemory",
            "MemoryApiController#searchMemories",
            "MemoryApiController#tieredContext",
            "MemoryApiController#expandContext",
            "MemoryApiController#callTool",
            "SessionController#append",
            "RecordController#records",
            "TaskController#begin",
            "EventController#apply",
            "ForgetController#preview",
            "DreamingController#run",
            "OkfController#export",
            "ReviewController#list")) {
      assertThat(routes).as(route).containsKey(route);
      var reached = graph.walk(routes.get(route)).reached().stream().map(MethodRef::toString);
      assertThat(reached).as(route + " reaches the resolver").contains("RequestIdentity#principal");
    }
  }

  /**
   * The negative control: the defects this guard exists for, written as a route would write them,
   * are each found. {@link Bypass#workingMemory} is #157 (the unchecked facade forms), {@link
   * Bypass#consolidate} is #473 (a service's unchecked twin of a checked method), and {@link
   * Bypass#erase} on an operator route is #474 (acting as the data subject). The shapes the review
   * of #489 named live in {@code AdminRouteFixture}: a method-level admin path, a forged approval,
   * an assembled principal, an anonymous Runnable, a call through a JDK interface, the facade's
   * accessors to other stores, and a facade method whose types are not memory model types.
   */
  @Test
  void theDefectsThisGuardExistsForAreFound() {
    var graph = new Graph(true);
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
    assertFound(
        workingMemory, "unchecked-twin Memory#session", "unchecked-twin Memory#clearSession");

    var consolidate =
        graph.walk(new Route(new MethodRef(owner, "consolidate", "(" + SCOPE + ")V"), false));
    assertFound(consolidate, "unchecked-twin RoutePrincipalConformanceTest$Bypass#flush");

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
    assertFound(erase, "subject-as-operator Principal#user");

    var asserted =
        graph.walk(
            new Route(
                new MethodRef(
                    owner,
                    "asserted",
                    "(Lcom/integrallis/memory/facade/Memory;" + SCOPE + "Ljava/lang/String;)V"),
                false));
    assertFound(asserted, "request-principal Principal#user", "request-principal Principal#agent");

    var assertedCatalog =
        graph.walk(
            new Route(
                new MethodRef(
                    owner, "assertedCatalog", "(Lcom/integrallis/memory/facade/Memory;)V"),
                false));
    assertFound(
        assertedCatalog,
        "asserted-callers MemoryResources#<init>",
        "asserted-callers MemoryTools#<init>",
        "asserted-callers ToolCallers#ASSERTED");

    var fixture = graph.routesIn(FIXTURE + "AdminRouteFixture");
    assertThat(fixture.get("AdminRouteFixture#forgedApproval").operator())
        .as("a method-level /api/v1/admin/ path is an operator route")
        .isTrue();
    assertThat(fixture.get("AdminRouteFixture#anonymousRunnable").operator()).isFalse();
    assertFound(
        graph.walk(fixture.get("AdminRouteFixture#forgedApproval")),
        "forged-approval ErasureAuthority$Decision$Allowed#<init>");
    assertFound(
        graph.walk(fixture.get("AdminRouteFixture#assembledPrincipal")),
        "subject-as-operator Principal#<init>");
    assertFound(
        graph.walk(fixture.get("AdminRouteFixture#anonymousRunnable")),
        "unchecked-twin Memory#clearSession");
    assertFound(
        graph.walk(fixture.get("AdminRouteFixture#throughAJdkInterface")),
        "no-principal Memory#sessions");
    assertFound(
        graph.walk(fixture.get("AdminRouteFixture#accessors")),
        "no-principal Memory#dreaming",
        "no-principal DreamCadence#proposals",
        "no-principal Memory#secured",
        "no-principal SecuredMemoryStore#attachments",
        "no-principal Attachments#count");
    assertFound(
        graph.walk(fixture.get("AdminRouteFixture#status")), "no-principal Memory#erasureStatus");
    // Behind static helpers outside the adapter code (re-review of #489): the helper is walked,
    // and on an operator route any principal or approval a non-adapter method hands back is a
    // finding at the route's call.
    assertFound(
        graph.walk(fixture.get("AdminRouteFixture#uncheckedThroughAHelper")),
        "unchecked-twin Memory#clearSession");
    assertFound(
        graph.walk(fixture.get("AdminRouteFixture#forgedThroughAHelper")),
        "minted-principal ProbeHelper#forge",
        "minted-principal ProbeHelper#asSubject",
        "forged-approval ErasureAuthority$Decision$Allowed#<init>",
        "subject-as-operator Principal#user");
  }

  /**
   * The configuration report's filter drops only the engine's counters: a facade call naming a
   * segment (re-review of #489: {@code memory.erasureStatus(ns, user)} in the report leaked another
   * segment's certificate) is never dropped.
   */
  @Test
  void theConfigurationReportFilterDropsOnlyEngineCounters() {
    assertThat(
            configReportCounter(
                "no-principal MemoryStore#rerankRuns()J at ConfigController#config#1"))
        .isTrue();
    assertThat(
            configReportCounter(
                "no-principal Memory#erasureStatus(Ljava/lang/String;Ljava/lang/String;)"
                    + "Ljava/util/Optional; at ConfigController#config#1"))
        .isFalse();
    assertThat(
            configReportCounter(
                "no-principal Memory#tornBytesDropped()Ljava/util/Map; at ConfigController#config#1"))
        .isFalse();
    assertThat(
            configReportCounter(
                "no-principal Attachments#describe()Ljava/lang/String; at ConfigController#config#1"))
        .isFalse();
    assertThat(
            configReportCounter(
                "no-principal MemoryStore#records(Lapi/model/MemoryScope;)Ljava/util/List;"
                    + " at ConfigController#config#1"))
        .isFalse();
    // #497: an argument, a list, an Optional of anything but a String, or void is not a counter.
    assertThat(
            configReportCounter(
                "no-principal MemoryStore#vectorOf(Lcom/integrallis/memory/api/model/MemoryScope;Ljava/lang/String;)Ljava/util/Optional;"
                    + " at ConfigController#config#1"))
        .isFalse();
    assertThat(
            configReportCounter(
                "no-principal ErasureLedger#entries()Ljava/util/List; at ConfigController#config#1"))
        .isFalse();
    assertThat(
            configReportCounter(
                "no-principal MemoryStore#intentClassifier()Ljava/util/Optional;"
                    + " at ConfigController#config#1"))
        .isFalse();
    assertThat(
            configReportCounter(
                "no-principal MemoryStore#purgeErasedBytes()V at ConfigController#config#1"))
        .isFalse();
    assertThat(
            configReportCounter(
                "no-principal MemoryStore#erasureLedger()Lapi/erasure/ErasureLedger;"
                    + " at ConfigController#config#1"))
        .as("an accessor handing out a store, every call on which is checked in turn")
        .isTrue();
    assertThat(
            configReportCounter(
                "no-principal MemoryStore#indexDiagnostics()Ljava/util/Map;"
                    + " at ConfigController#config#1"))
        .isTrue();
  }

  /**
   * The negative control for the configuration report's filter (#497): engine calls whose types are
   * not memory model types, written into a route, are findings the filter keeps. Reading every
   * tenant's erasure certificates, reading any record's embedding by id, and a write taking
   * non-model types were all dropped as "counters" while the filter only looked for model types.
   */
  @Test
  void theConfigurationReportFilterKeepsEngineCallsThatAreNotCounters() {
    var graph = new Graph(true);
    var walk =
        graph.walk(
            graph.routesIn(FIXTURE + "AdminRouteFixture").get("AdminRouteFixture#engineReads"));
    var kept = new TreeMap<String, String>(walk.findings());
    kept.keySet().removeIf(RoutePrincipalConformanceTest::configReportCounter);
    var dropped =
        Stream.of(
                "no-principal ErasureLedger#entries(",
                "no-principal MemoryStore#vectorOf(",
                "no-principal MemoryStore#applyPredicateConsolidation(")
            .filter(call -> kept.keySet().stream().noneMatch(key -> key.startsWith(call)))
            .toList();
    assertThat(dropped).as("engine calls the filter dropped as counters").isEmpty();
  }

  private static void assertFound(Walk walk, String... calls) {
    for (var call : calls) {
      assertThat(walk.findings().keySet())
          .as("found: " + call)
          .anyMatch(key -> key.startsWith(call + "("));
    }
  }

  /** The shapes of #157, #473 and #474, for the negative control. Never called. */
  @SuppressWarnings("unused")
  static final class Bypass {
    void workingMemory(
        com.integrallis.memory.facade.Memory memory,
        com.integrallis.memory.api.model.MemoryScope session,
        com.integrallis.memory.api.model.MemoryMessage turn) {
      memory.session(session);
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

    /**
     * A route wiring the asserted callers into a projection or catalog (review of #586): the
     * request's fields would name the principal.
     */
    void assertedCatalog(com.integrallis.memory.facade.Memory memory) {
      new com.integrallis.memory.mcp.MemoryResources(memory, "t").list("u");
      new com.integrallis.memory.mcp.MemoryTools(memory, "t").specs();
      com.integrallis.memory.mcp.ToolCallers.ASSERTED.principal("t", "u", "");
    }

    /** A route minting its principal from the request's userId and agentId (#458). */
    void asserted(
        com.integrallis.memory.facade.Memory memory,
        com.integrallis.memory.api.model.MemoryScope scope,
        String agentId) {
      var who =
          agentId == null
              ? com.integrallis.memory.api.security.Principal.user(
                  scope.scopeId(), scope.tenantId())
              : com.integrallis.memory.api.security.Principal.agent(
                  agentId, scope.tenantId(), scope.scopeId());
      memory.clearSession(who, scope);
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

    /**
     * Whether the negative-control fixture's classes take part. They implement JDK interfaces
     * (Runnable, Supplier), so on the real routes they would be reached as overrides of calls no
     * real route makes to them.
     */
    private final boolean withFixture;

    Graph() {
      this(false);
    }

    Graph(boolean withFixture) {
      this.withFixture = withFixture;
    }

    private Map<String, Set<String>> subtypes;

    /** Every route handler: {@code Controller#method} to its route. */
    Map<String, Route> routes() {
      var routes = new TreeMap<String, Route>();
      for (var name : adapterClassNames()) {
        if (name.startsWith(SERVER)) {
          routes.putAll(routesIn(name));
        }
      }
      return routes;
    }

    /** The routes one {@code @RestController} class declares; empty for any other class. */
    Map<String, Route> routesIn(String name) {
      var routes = new TreeMap<String, Route>();
      {
        var model = load(name).orElseThrow();
        if (!annotated(annotations(model), "RestController")) {
          return routes;
        }
        var base = basePath(model);
        for (var method : model.methods()) {
          var annotations =
              method
                  .findAttribute(java.lang.classfile.Attributes.runtimeVisibleAnnotations())
                  .map(RuntimeVisibleAnnotationsAttribute::annotations)
                  .orElse(List.of());
          var mapping =
              annotations.stream()
                  .filter(a -> MAPPINGS.contains(simple(internal(a.classSymbol()))))
                  .findFirst();
          if (mapping.isPresent()) {
            var ref =
                new MethodRef(
                    name, method.methodName().stringValue(), method.methodType().stringValue());
            var key = simple(name) + "#" + ref.name();
            // The class path and the method's own path together: a method-level
            // @PostMapping("/api/v1/admin/...") on any controller is an operator route too.
            var full = (base + "/" + pathOf(mapping.get())).replaceAll("/+", "/");
            var operator = (full + "/").startsWith(OPERATOR);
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
        // Each call site of one callee in one method gets its own index, so an allowed site does
        // not cover a second call of the same method added beside it.
        var sites = new HashMap<MethodRef, Integer>();
        for (var element : code.get()) {
          if (element instanceof java.lang.classfile.instruction.FieldInstruction field
              && field.owner().asInternalName().equals(TOOL_CALLERS_CLASS)
              && field.name().equalsString("ASSERTED")
              && !ASSERTED_HOMES.contains(at.owner())) {
            found.putIfAbsent(
                "asserted-callers ToolCallers#ASSERTED(field) at " + at, at.toString());
          }
          var callees = new ArrayList<MethodRef>();
          if (element instanceof InvokeInstruction call) {
            callees.add(
                new MethodRef(
                    call.owner().asInternalName(),
                    call.name().stringValue(),
                    call.type().stringValue()));
          } else if (element instanceof InvokeDynamicInstruction indy) {
            for (var argument : indy.bootstrapArgs()) {
              if (argument instanceof DirectMethodHandleDesc handle
                  && handle.lookupDescriptor().startsWith("(")) {
                callees.add(
                    new MethodRef(
                        internal(handle.owner()), handle.methodName(), handle.lookupDescriptor()));
              }
            }
          }
          for (var callee : callees) {
            var site = sites.merge(callee, 1, Integer::sum);
            check(at, callee, site, operatorRoute, found);
            if (staticHelper(element, callee)) {
              // A static helper outside the adapter code (memory-facade, memory-api) runs in the
              // request as surely as adapter code does (#489 re-review), so it is walked too.
              queue.add(callee);
            }
            if (adapter(callee.owner())) {
              queue.addAll(targets(callee));
              if (callee.name().equals("<init>")) {
                // An instance of an adapter class (an anonymous Runnable handed to an executor, a
                // local class): any of its methods may run, so all of them are walked.
                load(callee.owner())
                    .ifPresent(
                        model ->
                            model
                                .methods()
                                .forEach(
                                    m ->
                                        queue.add(
                                            new MethodRef(
                                                callee.owner(),
                                                m.methodName().stringValue(),
                                                m.methodType().stringValue()))));
              }
            } else if (!UNIVERSAL.contains(callee.owner())) {
              // A call through a JDK or memory-api interface (Runnable.run, Function.apply, a
              // memory-api SPI) runs whichever adapter class implements it.
              for (var sub : subtypesOf(callee.owner())) {
                var override = new MethodRef(sub, callee.name(), callee.descriptor());
                if (method(override).isPresent()) {
                  queue.add(override);
                }
              }
            }
          }
        }
      }
      return new Walk(found, seen);
    }

    private void check(
        MethodRef at,
        MethodRef callee,
        int site,
        boolean operatorRoute,
        Map<String, String> found) {
      var params = parameters(callee.descriptor());
      var passesPrincipal = params.contains(PRINCIPAL);
      var where = " at " + at + "#" + site;
      var call = callee + callee.descriptor().replace("Lcom/integrallis/memory/", "L") + where;
      if (engine(callee.owner())) {
        // Anything past the adapter boundary that takes no principal: the facade's unchecked forms,
        // its accessors to other stores (engine(), sessions(), secured(), dreaming()), and every
        // method of those stores, whatever types it carries.
        if (!passesPrincipal) {
          found.putIfAbsent(
              (hasCheckedTwin(callee) ? "unchecked-twin " : "no-principal ") + call, at.toString());
        }
      } else if (adapter(callee.owner())
          && params.contains(SCOPE)
          && !passesPrincipal
          && hasCheckedTwin(callee)
          && !(at.owner().equals(callee.owner())
              && at.name().equals(callee.name())
              && parameters(at.descriptor()).contains(PRINCIPAL))) {
        found.putIfAbsent("unchecked-twin " + call, at.toString());
      }
      if (callee.owner().equals(PRINCIPAL_CLASS)
          && callee.name().equals("<init>")
          && !at.owner().equals(PRINCIPAL_CLASS)) {
        // The canonical constructor, not a factory: a principal assembled field by field.
        found.putIfAbsent(
            (operatorRoute ? "subject-as-operator " : "principal-constructed ") + call,
            at.toString());
      }
      if (operatorRoute
          && callee.owner().equals(PRINCIPAL_CLASS)
          && (callee.name().equals("user") || callee.name().equals("agent"))) {
        found.putIfAbsent("subject-as-operator " + call, at.toString());
      }
      if (callee.name().equals("<init>")
          && ASSERTED_CONSTRUCTORS.contains(callee.owner() + callee.descriptor())
          && !callee.owner().equals(at.owner())) {
        // A catalog or projection built on the asserted callers (#458 S1, review of #586).
        found.putIfAbsent("asserted-callers " + call, at.toString());
      }
      if (!operatorRoute
          && callee.owner().equals(PRINCIPAL_CLASS)
          && FACTORIES.contains(callee.name())
          && !at.owner().equals(RESOLVER)) {
        // A principal minted from what the request names (#458 S1): who the caller is comes from
        // the credential, through RequestIdentity, and nowhere else on a route.
        found.putIfAbsent("request-principal " + call, at.toString());
      }
      var returns =
          MethodTypeDesc.ofDescriptor(callee.descriptor()).returnType().descriptorString();
      if (operatorRoute
          && !adapter(callee.owner())
          && !callee.owner().equals(PRINCIPAL_CLASS)
          && (returns.equals(PRINCIPAL) || returns.equals("L" + APPROVAL + ";"))) {
        // A principal or an approval handed back by code outside the adapter (a helper, an
        // approval's principalFor): on an operator route, where it came from is the question
        // (#489 re-review), so each such call is keyed and justified.
        found.putIfAbsent("minted-principal " + call, at.toString());
      }
      if (operatorRoute && callee.owner().equals(APPROVAL) && callee.name().equals("<init>")) {
        // An approval the route wrote itself: principalFor on it would act as whoever the route
        // named (a body field, the subject), the shape of #474 with the factory hidden.
        found.putIfAbsent("forged-approval " + call, at.toString());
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
          if (!withFixture && name.startsWith(FIXTURE)) {
            continue;
          }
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
              MemoryServerApplication.class,
              com.integrallis.memory.mcp.MemoryTools.class,
              com.integrallis.memory.guardfixture.AdminRouteFixture.class)) {
        var prefix =
            anchor == MemoryServerApplication.class
                ? SERVER
                : anchor == com.integrallis.memory.mcp.MemoryTools.class ? MCP : FIXTURE;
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

    /** A static call into memory-facade or memory-api code other than the facade class itself. */
    private static boolean staticHelper(java.lang.classfile.CodeElement element, MethodRef callee) {
      return element instanceof InvokeInstruction call
          && call.opcode() == java.lang.classfile.Opcode.INVOKESTATIC
          && !callee.owner().equals(MEMORY)
          && (callee.owner().startsWith("com/integrallis/memory/facade/")
              || callee.owner().startsWith("com/integrallis/memory/api/"));
    }

    /**
     * The facade and the stores below it: the boundary a route must cross with a principal. Value
     * types the engine hands back (a proposal, a task's status) are not stores; a call on one reads
     * what a principal-checked call already returned.
     */
    private static boolean engine(String owner) {
      return STORES.contains(owner);
    }

    private static boolean adapter(String owner) {
      return owner.startsWith(SERVER) || owner.startsWith(MCP) || owner.startsWith(FIXTURE);
    }

    private static List<java.lang.classfile.Annotation> annotations(ClassModel model) {
      return model
          .findAttribute(java.lang.classfile.Attributes.runtimeVisibleAnnotations())
          .map(RuntimeVisibleAnnotationsAttribute::annotations)
          .orElse(List.of());
    }

    /** The class-level {@code @RequestMapping} path; empty without one. */
    private static String basePath(ClassModel model) {
      for (var annotation : annotations(model)) {
        if (annotation
            .classSymbol()
            .descriptorString()
            .equals("Lorg/springframework/web/bind/annotation/RequestMapping;")) {
          return pathOf(annotation);
        }
      }
      return "";
    }

    /** A mapping annotation's first {@code value} or {@code path}; empty without one. */
    private static String pathOf(java.lang.classfile.Annotation annotation) {
      for (var element : annotation.elements()) {
        var name = element.name().stringValue();
        if ((name.equals("value") || name.equals("path"))
            && element.value() instanceof java.lang.classfile.AnnotationValue.OfArray array
            && !array.values().isEmpty()
            && array.values().getFirst()
                instanceof java.lang.classfile.AnnotationValue.OfString path) {
          return path.stringValue();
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
