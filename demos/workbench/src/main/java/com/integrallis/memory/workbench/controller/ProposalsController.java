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
package com.integrallis.memory.workbench.controller;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.core.dreaming.Citation;
import com.integrallis.memory.core.dreaming.ProposalDiff;
import com.integrallis.memory.core.dreaming.ProposedGeneration;
import com.integrallis.memory.core.dreaming.StaleProposalException;
import com.integrallis.memory.facade.ProposalReview;
import com.integrallis.memory.workbench.MemoryRig;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * The proposal review page (#29): dream over a user's memories, read a kept proposal as a diff
 * (each change's target as the segment holds it, what the change would write, and its
 * deliberation), and accept or reject it. Acceptance is the library's compare-and-set: a segment
 * that moved since the proposal is refused, and the page shows the message naming what changed.
 */
@Controller
public class ProposalsController {

  private static final String DEFAULT_USER = "demo-user";

  private final MemoryRig rig;

  public ProposalsController(MemoryRig rig) {
    this.rig = rig;
  }

  @GetMapping("/proposals")
  public String proposals(
      @RequestParam(required = false) String userId,
      @RequestParam(required = false) String id,
      Model model) {
    var user = userId == null || userId.isBlank() ? DEFAULT_USER : userId;
    model.addAttribute("currentPage", "proposals");
    model.addAttribute("pageTitle", "Proposals - Agentic Memory Workbench");
    model.addAttribute("userId", user);
    var listed = new ArrayList<Map<String, Object>>();
    for (var proposal : rig.proposals(user)) {
      listed.add(summaryOf(proposal));
    }
    model.addAttribute("proposals", listed);
    var selected = id != null && !id.isBlank() ? id : null;
    if (selected == null && !listed.isEmpty()) {
      selected = (String) listed.getLast().get("id");
    }
    if (selected != null) {
      rig.proposalDiff(user, selected).ifPresent(diff -> model.addAttribute("diff", diffOf(diff)));
    }
    return "proposals";
  }

  @PostMapping("/proposals/dream")
  public String dream(@RequestParam String userId, RedirectAttributes flash) {
    var proposal = rig.dream(userId);
    flash.addFlashAttribute(
        "message",
        proposal.isIdentity()
            ? "Dreamed: the stage ran and proposed nothing."
            : "Dreamed: " + proposal.changes().size() + " change(s) proposed.");
    return redirect(userId, proposal.id());
  }

  @PostMapping("/proposals/{id}/accept")
  public String accept(
      @PathVariable String id, @RequestParam String userId, RedirectAttributes flash) {
    try {
      var accepted = rig.accept(userId, id);
      flash.addFlashAttribute(
          "message",
          "Accepted " + short12(id) + ": " + accepted.applied().size() + " change(s) committed.");
      return redirect(userId, null);
    } catch (StaleProposalException
        | ProposalReview.ProposalRefusedException
        | ProposalReview.AcceptanceIncompleteException
        | NoSuchElementException e) {
      flash.addFlashAttribute("error", e.getMessage());
      return redirect(userId, id);
    }
  }

  @PostMapping("/proposals/{id}/reject")
  public String reject(
      @PathVariable String id, @RequestParam String userId, RedirectAttributes flash) {
    flash.addFlashAttribute(
        "message",
        rig.reject(userId, id)
            ? "Rejected " + short12(id) + ": nothing was written."
            : "No proposal " + short12(id) + " is kept.");
    return redirect(userId, null);
  }

  private static String redirect(String userId, String id) {
    var uri = UriComponentsBuilder.fromPath("/proposals").queryParam("userId", userId);
    if (id != null) {
      uri.queryParam("id", id);
    }
    return "redirect:" + uri.encode().build().toUriString();
  }

  private static Map<String, Object> summaryOf(ProposedGeneration proposal) {
    var out = new LinkedHashMap<String, Object>();
    out.put("id", proposal.id());
    out.put("shortId", short12(proposal.id()));
    out.put("proposedAt", proposal.proposedAt().toString());
    out.put("stages", String.join(", ", proposal.stages()));
    out.put("changes", proposal.changes().size());
    return out;
  }

  private static Map<String, Object> diffOf(ProposalDiff diff) {
    var out = summaryOf(diff.proposal());
    out.put("current", diff.current());
    out.put("basisState", short12(diff.proposal().basis().state().orElse("")));
    out.put("currentState", short12(diff.currentState()));
    out.put("records", diff.proposal().basis().records());
    var entries = new ArrayList<Map<String, Object>>();
    for (var entry : diff.entries()) {
      var line = new LinkedHashMap<String, Object>();
      line.put("op", entry.operation().name());
      line.put("target", entry.target().orElse(""));
      line.put("before", entry.before().map(MemoryRecord::content).orElse(""));
      line.put("beforeOpen", entry.before().map(r -> r.validity().isOpenValidity()).orElse(false));
      line.put("after", entry.after().map(MemoryRecord::content).orElse(""));
      line.put("afterId", entry.after().map(MemoryRecord::id).orElse(""));
      line.put("stage", entry.deliberation().stage());
      line.put("rationale", entry.deliberation().rationale());
      line.put("inputs", inputsOf(entry.deliberation().inputs()));
      entries.add(line);
    }
    out.put("entries", entries);
    return out;
  }

  private static List<String> inputsOf(List<Citation> inputs) {
    var out = new ArrayList<String>();
    for (var input : inputs) {
      out.add(
          switch (input) {
            case Citation.RecordInput r -> r.recordId() + " @" + short12(r.contentHash());
            case Citation.TranscriptSpan s ->
                "session " + s.sessionId() + " [" + s.from() + ", " + s.to() + ")";
          });
    }
    return out;
  }

  private static String short12(String hash) {
    return hash.length() > 12 ? hash.substring(0, 12) : hash;
  }
}
