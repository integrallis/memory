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
package com.integrallis.memory.workbench.scenario;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import org.junit.jupiter.api.Test;

/**
 * Every action a scenario step can name is one some shipped scenario plays. QUERY and DELETE were
 * declared, handled by placeholders that reported success and did nothing, and used by no scenario:
 * an action nothing plays is either a stub or dead, and neither belongs in the list.
 */
class ScenarioActionsTest {

  @Test
  void everyActionTypeIsPlayedBySomeShippedScenario() {
    var played = EnumSet.noneOf(ScenarioStep.ActionType.class);
    new PredefinedScenarios()
        .getAllScenarios()
        .forEach(scenario -> scenario.getSteps().forEach(step -> played.add(step.getAction())));

    assertThat(played).containsExactlyInAnyOrder(ScenarioStep.ActionType.values());
  }
}
