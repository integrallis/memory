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
package com.integrallis.memory.server.api.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * One conversation turn appended to a working-memory session.
 *
 * @param userId the subject the session belongs to
 * @param namespace the tenant; the default when absent
 * @param role user, assistant, system or tool
 * @param content the turn's text
 * @param occurredAt when it was said, ISO-8601; the server clock when absent
 * @param agentId the agent acting for the user, whose session this is (#83, #216); the user when
 *     absent
 */
public record SessionMessageRequest(
    @NotBlank(message = "User ID is required") String userId,
    String namespace,
    @NotBlank(message = "Role is required") String role,
    @NotBlank(message = "Content is required") String content,
    String occurredAt,
    String agentId) {}
