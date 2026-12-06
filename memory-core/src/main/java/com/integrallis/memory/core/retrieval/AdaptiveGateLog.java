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
package com.integrallis.memory.core.retrieval;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * What {@link AdaptiveFusion}'s gate saw and decided across recalls (#12): how many fusions ran,
 * how many weighted a channel 0 or found every channel flat, each channel's mean and standard
 * deviation of weight, and the last fusion's inputs. The weights are derived per query, so a
 * configuration line cannot carry them; this is where they are recorded beside the configuration.
 * Safe for concurrent recalls.
 */
public final class AdaptiveGateLog {

  private long fusions;
  private long channelZeroed;
  private long allFlat;
  private final Map<String, double[]> weights = new TreeMap<>(); // channel -> {n, sum, sumSq}
  private String last = "";

  /**
   * Records one fusion's gate.
   *
   * @param channels the channel each ranking came from, parallel to the gate's channels
   * @param gate what {@link AdaptiveFusion#gate} computed for them
   */
  public synchronized void record(List<String> channels, AdaptiveFusion.Gate gate) {
    if (channels.size() != gate.channels().size()) {
      throw new IllegalArgumentException(
          channels.size() + " channel names for a gate over " + gate.channels().size());
    }
    fusions++;
    if (gate.allFlat()) {
      allFlat++;
    } else if (gate.channels().stream().anyMatch(c -> c.weight() == 0.0)) {
      channelZeroed++;
    }
    var line = new StringBuilder();
    for (int i = 0; i < channels.size(); i++) {
      var name = channels.get(i);
      var channel = gate.channels().get(i);
      var stats = weights.computeIfAbsent(name, n -> new double[3]);
      stats[0]++;
      stats[1] += channel.weight();
      stats[2] += channel.weight() * channel.weight();
      line.append(line.isEmpty() ? "" : "; ")
          .append(name)
          .append(" top=")
          .append(number(channel.top()))
          .append(" second=")
          .append(number(channel.second()))
          .append(" min=")
          .append(number(channel.min()))
          .append(" n=")
          .append(channel.size())
          .append(" separation=")
          .append(number(channel.separation()))
          .append(" weight=")
          .append(number(channel.weight()));
    }
    last = line.toString();
  }

  /**
   * The log as {@code /api/v1/config} reports it under {@code fusion.gate}: {@code gate} (the
   * rule), {@code fusions}, {@code channelZeroed}, {@code allFlat}, {@code weight.<channel>.mean}
   * and {@code .stddev} (population), and {@code last}.
   */
  public synchronized Map<String, String> describe() {
    var out = new LinkedHashMap<String, String>();
    out.put("gate", AdaptiveFusion.RULE);
    out.put("fusions", String.valueOf(fusions));
    out.put("channelZeroed", String.valueOf(channelZeroed));
    out.put("allFlat", String.valueOf(allFlat));
    weights.forEach(
        (name, stats) -> {
          var mean = stats[1] / stats[0];
          var variance = Math.max(0.0, stats[2] / stats[0] - mean * mean);
          out.put("weight." + name + ".mean", number(mean));
          out.put("weight." + name + ".stddev", number(Math.sqrt(variance)));
        });
    out.put("last", last);
    return out;
  }

  private static String number(double value) {
    return Double.isNaN(value) ? "-" : String.format(Locale.ROOT, "%.3f", value);
  }
}
