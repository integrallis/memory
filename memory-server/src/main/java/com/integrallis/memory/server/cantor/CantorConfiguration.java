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
package com.integrallis.memory.server.cantor;

import com.integrallis.memory.mcp.StructuredMemoryTools;
import com.integrallis.memory.server.access.RouteCredentials;
import com.integrallis.memory.server.guarded.GuardedServerSettings;
import com.integrallis.memory.server.guarded.GuardedSessions;
import com.integrallis.memory.server.structured.StructuredAccess;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/** Explicit integrated candidate; startup cannot silently select the legacy freeform pipeline. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "memory.server.cantor.enabled", havingValue = "true")
public class CantorConfiguration {
  /** CANTOR authenticates with the guarded deployment's accounts, not the server's token (#187). */
  @Bean
  RouteCredentials cantorRouteCredentials(@Qualifier("guardedAccess") StructuredAccess access) {
    return new RouteCredentials(
        "/api/v1/cantor/", "guarded deployment credentials", access::admits);
  }

  @Bean
  CantorCatalog cantorCatalog(
      GuardedServerSettings settings,
      GuardedSessions sessions,
      ObjectMapper json,
      @Value("${memory.server.cantor.aliases:}") String aliasesFile,
      @Value("${memory.server.cantor.relation-templates:}") String templatesFile,
      @Value("${memory.server.cantor.source-update-policy:product_explicit}")
          String sourceUpdatePolicy)
      throws IOException {
    var templates = new LinkedHashMap<String, java.util.List<String>>();
    if (!templatesFile.isBlank()) {
      StructuredMemoryTools.object(
              json.readValue(Files.readString(Path.of(templatesFile)), Object.class))
          .forEach(
              (relation, value) -> {
                if (!(value instanceof java.util.List<?> list)
                    || !list.stream().allMatch(item -> item instanceof String))
                  throw new IllegalArgumentException("Relation templates must be text lists");
                templates.put(relation, list.stream().map(String.class::cast).toList());
              });
    }
    Map<String, Object> aliases =
        aliasesFile.isBlank()
            ? Map.of()
            : StructuredMemoryTools.object(
                json.readValue(Files.readString(Path.of(aliasesFile)), Object.class));
    if (!java.util.Set.of("entities", "relations", "inverseRelations")
        .containsAll(aliases.keySet()))
      throw new IllegalArgumentException("Unknown alias configuration field");
    var catalog =
        new CantorCatalog(
            settings,
            names(aliases, "entities"),
            names(aliases, "relations"),
            names(aliases, "inverseRelations"),
            CantorCatalog.SourceUpdatePolicy.parse(sourceUpdatePolicy),
            templates);
    // This dependency owns the journal lease before binding aliases to that physical history.
    java.util.Objects.requireNonNull(sessions);
    CatalogBinding.bind(Path.of(settings.dataDirectory()), catalog);
    return catalog;
  }

  @Bean
  @ConditionalOnMissingBean(CantorModel.class)
  CantorModel cantorModel(
      ObjectMapper json,
      @Value("${memory.server.cantor.inference-enabled:false}") boolean inferenceEnabled,
      @Value("${memory.server.cantor.model-base-url:}") String baseUrl,
      @Value("${memory.server.cantor.model:}") String model,
      @Value("${memory.server.cantor.receipts:}") String receipts,
      @Value("${memory.server.cantor.routing-scope:}") String routingScope,
      @Value("${memory.server.cantor.max-output-tokens:2048}") int cap) {
    if (!inferenceEnabled)
      return (stage, request) -> {
        throw new IllegalStateException("CANTOR inference is disabled");
      };
    if (baseUrl.isBlank() || model.isBlank() || receipts.isBlank())
      throw new IllegalArgumentException(
          "Explicit local model, endpoint and receipt directory required");
    return new RecordedCantorModel(
        URI.create(baseUrl),
        model,
        Path.of(receipts),
        cap,
        routingScope.isBlank() ? null : routingScope,
        json);
  }

  @Bean
  RelationTemplates relationTemplates(CantorCatalog catalog) {
    return RelationTemplates.of(catalog.relationTemplates());
  }

  @Bean
  GroundedAdmission groundedAdmission(
      CantorCatalog catalog,
      CantorModel model,
      RelationTemplates templates,
      @Value("${memory.server.cantor.template-authority:correcting}") String templateAuthority) {
    return new GroundedAdmission(
        catalog, model, templates, RelationTemplates.Authority.of(templateAuthority));
  }

  /**
   * The answering path, with search width defaulted narrow on measured grounds.
   *
   * <p>{@code beam-width} defaults to 1 and {@code max-detours} to 0 because widening the per-hop
   * search was measured not to pay on this workload: three quarters of hops declare exactly one
   * relation for the entity they have reached, and enumerating the branches a chain declined showed
   * that even a perfect selector would gain about seven answers while exposing roughly 149 correct
   * ones to a wrong alternative. Both switches remain settable, and both are reported in {@code
   * /capabilities}, so an operator can widen them and a measurement can tell that they did. A
   * switch that silently does nothing produces an ablation that reads as "this stage does not
   * matter" when the truth is "this stage never ran".
   */
  @Bean
  CantorAnswerer cantorAnswerer(
      CantorCatalog catalog,
      CantorModel model,
      @Value("${memory.server.cantor.confirm-from-neighbourhood:false}")
          boolean confirmFromNeighbourhood,
      @Value("${memory.server.cantor.max-detours:0}") int maxDetours,
      @Value("${memory.server.cantor.beam-width:1}") int beamWidth) {
    return new CantorAnswerer(catalog, model, confirmFromNeighbourhood, maxDetours, beamWidth);
  }

  /**
   * Impact preview for a proposed replacement. Reads only; admits nothing and calls no model.
   *
   * <p>It is deliberately a separate endpoint rather than a step inside admission. The walk costs
   * retrieval per declared relation, and paying that on every write to produce a number most writes
   * do not need would be the wrong trade; a caller that wants the check asks for it.
   */
  @Bean
  SupersessionImpact supersessionImpact(CantorCatalog catalog) {
    return new SupersessionImpact(catalog);
  }

  private static Map<String, String> names(Map<String, Object> all, String key) {
    var result = new LinkedHashMap<String, String>();
    StructuredMemoryTools.object(all.getOrDefault(key, Map.of()))
        .forEach(
            (alias, value) -> {
              if (!(value instanceof String target))
                throw new IllegalArgumentException("Alias target must be text");
              result.put(alias, target);
            });
    return result;
  }
}
