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
package com.integrallis.memory.langchain4j;

import dev.langchain4j.invocation.InvocationContext;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;

/**
 * Whether an AI Service invocation saves its question off the calling thread (#349).
 *
 * <p>LangChain4j 1.23.0 runs an AI Service method whose return type is asynchronous or reactive
 * ({@code DefaultAiServices.isAsynchronousOrReactive}, {@code DefaultAiServices.java:179-185}: a
 * {@code CompletableFuture}, a {@code CompletionStage}, a {@code Flow.Publisher}, or a type an
 * adapter on the classpath maps to one) off the calling thread, and saves its question through
 * {@code ChatMemory.addAsync} ({@code :1176}). The started event's {@code InvocationContext} names
 * the interface and method ({@code interfaceName()}, {@code methodName()}, {@code
 * InvocationContext.java:30}, {@code :35} on every supported line), so the method's return type
 * tells. The adapters' types cannot be listed without their libraries; the Reactive Streams {@code
 * Publisher} (Reactor) and Mutiny's {@code Uni} are recognised by name. A type not recognised
 * leaves the invocation on the thread, where the store's check that the saved words are the
 * invocation's question still guards an unrelated save.
 */
final class AsyncServices {

  private static final Set<String> REACTIVE_NAMES =
      Set.of("org.reactivestreams.Publisher", "io.smallrye.mutiny.Uni");

  private AsyncServices() {}

  /** Whether every method of that name on the invocation's interface returns such a type. */
  static boolean isAsynchronous(InvocationContext context) {
    if (context == null || context.interfaceName() == null || context.methodName() == null) {
      return false;
    }
    var type = load(context.interfaceName());
    if (type == null) {
      return false;
    }
    var found = false;
    for (var method : type.getMethods()) {
      if (method.getName().equals(context.methodName())) {
        found = true;
        if (!isAsynchronousType(method.getReturnType())) {
          return false;
        }
      }
    }
    return found;
  }

  /**
   * Whether every method of that name on the invocation's interface returns LangChain4j's {@code
   * TokenStream}: a streaming invocation, whose answer, tool rounds and guardrails run on the
   * model's callback thread.
   */
  static boolean isStreaming(InvocationContext context) {
    if (context == null || context.interfaceName() == null || context.methodName() == null) {
      return false;
    }
    var type = load(context.interfaceName());
    if (type == null) {
      return false;
    }
    var found = false;
    for (var method : type.getMethods()) {
      if (method.getName().equals(context.methodName())) {
        found = true;
        if (!method.getReturnType().getName().equals("dev.langchain4j.service.TokenStream")) {
          return false;
        }
      }
    }
    return found;
  }

  static boolean isAsynchronousType(Class<?> type) {
    if (CompletionStage.class.isAssignableFrom(type)
        || Future.class.isAssignableFrom(type)
        || Flow.Publisher.class.isAssignableFrom(type)) {
      return true;
    }
    var seen = new HashSet<Class<?>>();
    var queue = new ArrayDeque<Class<?>>();
    queue.add(type);
    while (!queue.isEmpty()) {
      var next = queue.poll();
      if (!seen.add(next)) {
        continue;
      }
      if (REACTIVE_NAMES.contains(next.getName())) {
        return true;
      }
      if (next.getSuperclass() != null) {
        queue.add(next.getSuperclass());
      }
      for (var parent : next.getInterfaces()) {
        queue.add(parent);
      }
    }
    return false;
  }

  private static Class<?> load(String name) {
    for (var loader :
        new ClassLoader[] {
          Thread.currentThread().getContextClassLoader(), AsyncServices.class.getClassLoader()
        }) {
      if (loader == null) {
        continue;
      }
      try {
        return Class.forName(name, false, loader);
      } catch (ClassNotFoundException | LinkageError absent) {
        // Try the next loader.
      }
    }
    return null;
  }
}
