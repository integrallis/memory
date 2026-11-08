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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.integrallis.memory.api.inference.Embedder;
import com.integrallis.memory.api.model.MemoryMessage;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.security.Principal;
import com.integrallis.memory.cli.CliEnvironment;
import com.integrallis.memory.cli.EmbedderSource;
import com.integrallis.memory.cli.MemoryCli;
import com.integrallis.memory.core.dreaming.DreamCadence;
import com.integrallis.memory.facade.Memory;
import com.integrallis.memory.facade.TaskOptions;
import com.integrallis.memory.langchain4j.ConversationCaptureListener;
import com.integrallis.memory.langchain4j.MemoryChatMemoryStore;
import com.integrallis.memory.mcp.MemoryTools;
import com.integrallis.memory.spring.ai.ConversationCaptureAdvisor;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * #306: a turn counts toward dreaming's every-N-turns trigger the same way whichever surface added
 * it. The server is booted with {@code every-turns=1}, so the cadence fires once per turn the
 * sessions tier announces; each case adds turns through one surface, as that surface's caller
 * would, and the number of times the turn trigger fired must equal the number of genuinely new
 * turns: no fewer (the LangChain4j store's turns never counted before), and no more (a message
 * still in a framework's window is not a new turn when the window is saved again).
 *
 * <p>Task notes and the CLI's verbs are cases too. A note is a staged candidate, not a turn, and
 * the CLI has no verb that adds a turn; both must leave the trigger alone, so that a surface which
 * starts adding turns has to change this table.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "memory.server.facts.enabled=false",
      "memory.server.dreaming.trigger.every-turns=1"
    })
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TurnCadenceParityTest {

  @TestConfiguration
  static class Toys {
    @Bean
    Embedder embedder() {
      return new Embedder() {
        @Override
        public float[] embed(String text) {
          var vector = new float[8];
          vector[Math.floorMod(text.hashCode(), 8)] = 1;
          return vector;
        }

        @Override
        public int dimension() {
          return 8;
        }
      };
    }
  }

  private static final Pattern TASK_ID = Pattern.compile("task-[0-9a-f-]{36}");

  @Autowired Memory memory;
  @Autowired MockMvc mvc;
  @Autowired Embedder embedder;
  @LocalServerPort int port;

  @Value("${memory.server.token}")
  String token;

  /** A surface that adds turns, and how many genuinely new turns its case adds. */
  enum Surface {
    REST_SESSION_MESSAGES(2) {
      @Override
      void addTurns(TurnCadenceParityTest t, String user) throws Exception {
        for (var text : List.of("I moved to Lisbon.", "Noted.")) {
          t.mvc
              .perform(
                  post("/api/v1/sessions/s1/messages")
                      .contentType(MediaType.APPLICATION_JSON)
                      .content(
                          "{\"userId\":\""
                              + user
                              + "\",\"role\":\"user\",\"content\":\""
                              + text
                              + "\"}"))
              .andExpect(status().isCreated());
        }
      }
    },
    MCP_WORKING_MEMORY_ADD(2) {
      @Override
      void addTurns(TurnCadenceParityTest t, String user) {
        var tools = new MemoryTools(t.memory, "default");
        for (var text : List.of("I moved to Lisbon.", "Noted.")) {
          tools
              .tool("working_memory_add")
              .orElseThrow()
              .call(Map.of("sessionId", "s1", "userId", user, "content", text));
        }
      }
    },
    FACADE_APPEND(2) {
      @Override
      void addTurns(TurnCadenceParityTest t, String user) {
        var session = MemoryScope.of("default", user).withSession("s1");
        var who = Principal.user(user, "default");
        t.memory.append(
            who, session, MemoryMessage.user("I moved to Lisbon.", java.time.Instant.now()));
        t.memory.append(who, session, MemoryMessage.assistant("Noted.", java.time.Instant.now()));
      }
    },
    SPRING_AI_CAPTURE_ADVISOR(2) {
      @Override
      void addTurns(TurnCadenceParityTest t, String user) {
        var capture =
            ConversationCaptureAdvisor.builder()
                .sessions(t.memory.sessions())
                .session(MemoryScope.of("default", user).withSession("s1"))
                .build();
        var request =
            ChatClientRequest.builder()
                .prompt(
                    new Prompt(
                        List.of(
                            new org.springframework.ai.chat.messages.UserMessage(
                                "I moved to Lisbon."))))
                .build();
        var advised = capture.before(request, null);
        capture.after(
            ChatClientResponse.builder()
                .chatResponse(
                    new org.springframework.ai.chat.model.ChatResponse(
                        List.of(new Generation(new AssistantMessage("Noted.")))))
                .context(advised.context())
                .build(),
            null);
      }
    },
    LANGCHAIN4J_CAPTURE_LISTENER(2) {
      @Override
      void addTurns(TurnCadenceParityTest t, String user) {
        var capture =
            ConversationCaptureListener.builder()
                .sessions(t.memory.sessions())
                .conversationScoped("default", user)
                .executor(Runnable::run)
                .mode(ConversationCaptureListener.Mode.PER_EVENT)
                .build();
        var assistant =
            AiServices.builder(Assistant.class)
                .chatModel(answering("Noted."))
                .chatMemoryProvider(id -> MessageWindowChatMemory.withMaxMessages(20))
                .registerListeners(capture.listeners())
                .build();
        assistant.chat("default/" + user + "/s1", "I moved to Lisbon.");
        assertThat(capture.failures()).isZero();
      }
    },
    /**
     * LangChain4j's window, saved through the library's store after every message: three messages
     * through a window of two, then the same window saved again. Three new turns, not five (the
     * windows saved) and not zero.
     */
    LANGCHAIN4J_CHAT_MEMORY_STORE(3) {
      @Override
      void addTurns(TurnCadenceParityTest t, String user) {
        var store =
            new MemoryChatMemoryStore(
                t.memory.sessions(), MemoryChatMemoryStore.defaultScopes("default", user));
        var window =
            MessageWindowChatMemory.builder()
                .id("default/" + user + "/s1")
                .maxMessages(2)
                .chatMemoryStore(store)
                .build();
        window.add(UserMessage.from("I moved to Lisbon."));
        window.add(AiMessage.from("Noted."));
        window.add(UserMessage.from("And I work remotely."));
        store.updateMessages("default/" + user + "/s1", window.messages());
      }
    },
    FACADE_TASK_NOTE(0) {
      @Override
      void addTurns(TurnCadenceParityTest t, String user) {
        try (var task =
            t.memory.openTask(
                Principal.user(user, "default"),
                MemoryScope.of("default", user),
                TaskOptions.defaults())) {
          task.note("The build needs JDK 25.");
          task.succeed();
        }
      }
    },
    MCP_TASK_NOTE(0) {
      @Override
      void addTurns(TurnCadenceParityTest t, String user) {
        var tools = new MemoryTools(t.memory, "default");
        var begun = tools.tool("task_begin").orElseThrow().call(Map.of("userId", user));
        var matcher = TASK_ID.matcher(begun);
        assertThat(matcher.find()).as("a task id in %s", begun).isTrue();
        tools
            .tool("task_note")
            .orElseThrow()
            .call(Map.of("userId", user, "taskId", matcher.group(), "text", "JDK 25."));
      }
    },
    REST_TASK_NOTE(0) {
      @Override
      void addTurns(TurnCadenceParityTest t, String user) throws Exception {
        var begun =
            t.mvc
                .perform(
                    post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"" + user + "\"}"))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString();
        var matcher = TASK_ID.matcher(begun);
        assertThat(matcher.find()).as("a task id in %s", begun).isTrue();
        t.mvc
            .perform(
                post("/api/v1/tasks/" + matcher.group() + "/notes")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"userId\":\"" + user + "\",\"text\":\"JDK 25.\"}"))
            .andExpect(status().isCreated());
      }
    },
    /** The CLI has no verb that adds a turn; its writes (a memory, a task note) add none. */
    CLI_REMEMBER_AND_TASK_NOTE(0) {
      @Override
      void addTurns(TurnCadenceParityTest t, String user) throws Exception {
        t.cli(user, "remember", "The build needs JDK 25.");
        var begun = t.cli(user, "task", "begin");
        var matcher = TASK_ID.matcher(begun);
        assertThat(matcher.find()).as("a task id in %s", begun).isTrue();
        t.cli(user, "task", "note", matcher.group(), "JDK 25.");
      }
    };

    final int newTurns;

    Surface(int newTurns) {
      this.newTurns = newTurns;
    }

    abstract void addTurns(TurnCadenceParityTest t, String user) throws Exception;
  }

  static Stream<Surface> surfaces() {
    return Stream.of(Surface.values());
  }

  @ParameterizedTest
  @MethodSource("surfaces")
  void theTurnTriggerFiresOncePerNewTurnWhicheverSurfaceAddedIt(Surface surface) throws Exception {
    var user = "u-" + UUID.randomUUID();
    var before = memory.dreaming().fired(DreamCadence.Cause.TURNS);

    surface.addTurns(this, user);

    assertThat(memory.dreaming().fired(DreamCadence.Cause.TURNS) - before)
        .as("turn-trigger firings for %s", surface)
        .isEqualTo(surface.newTurns);
  }

  /** Runs the CLI against this server as {@code user}; its standard output. */
  private String cli(String user, String... args) throws Exception {
    Path home = Files.createTempDirectory("turn-cadence-cli-");
    var out = new ByteArrayOutputStream();
    var err = new ByteArrayOutputStream();
    var variables = new HashMap<String, String>();
    variables.put("MEMORY_HOME", home.toString());
    variables.put("MEMORY_TOKEN", token);
    var all = new java.util.ArrayList<String>();
    all.addAll(List.of("--server", "http://127.0.0.1:" + port, "--user", user));
    all.addAll(List.of(args));
    int exit;
    try (var outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
        var errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      exit =
          MemoryCli.run(
              new CliEnvironment(
                  variables,
                  home,
                  user,
                  outStream,
                  errStream,
                  EmbedderSource.of("the server's embedder", embedder)),
              all.toArray(String[]::new));
    }
    assertThat(exit)
        .as("memory %s: %s", String.join(" ", args), err.toString(StandardCharsets.UTF_8))
        .isZero();
    return out.toString(StandardCharsets.UTF_8);
  }

  interface Assistant {
    String chat(@MemoryId String conversation, @dev.langchain4j.service.UserMessage String text);
  }

  /** A model that always gives the same answer. */
  private static ChatModel answering(String reply) {
    return new ChatModel() {
      @Override
      public ChatResponse doChat(ChatRequest request) {
        return ChatResponse.builder().aiMessage(AiMessage.from(reply)).build();
      }
    };
  }
}
