#!/usr/bin/env python3
"""Self-check for admission_dataset.py (#35): every derivation rule on records shaped exactly like
the published files, the schema `check` enforces, the deterministic build and its checksum, and the
digest verification of the inputs. No model, no server, no network.

The MQuAKE record below is case 1 of MQuAKE-CF-3k-v2.json (princeton-nlp/MQuAKE, MIT), trimmed to
the fields the derivation reads; the other records follow the published field layouts.

    python3 check_admission_dataset.py
"""
import copy
import hashlib
import json
import os
import sys
import tempfile

import admission_dataset as ad

MQUAKE_CASE = {
    "case_id": 1,
    "requested_rewrite": [
        {"prompt": "{} is a citizen of", "relation_id": "P27", "subject": "Fernando Santos",
         "target_new": {"str": "United Kingdom", "id": "Q145"},
         "target_true": {"str": "Portugal", "id": "Q45"}},
        {"prompt": "The name of the current head of state in {} is", "relation_id": "P35",
         "subject": "United Kingdom",
         "target_new": {"str": "Emmerson Mnangagwa", "id": "Q510523"},
         "target_true": {"str": "Elizabeth II", "id": "Q9682"}},
    ],
    "single_hops": [
        {"cloze": "Fernando Santos is a citizen of", "answer": "Portugal",
         "answer_alias": ["POR", "Portuguese Republic", "\U0001F1F5\U0001F1F9"]},
        {"cloze": "The name of the current head of state in Portugal is",
         "answer": "Marcelo Rebelo de Sousa", "answer_alias": ["Marcelo de Sousa"]},
    ],
    "orig": {
        "triples": [["Q360687", "P27", "Q45"], ["Q45", "P35", "Q6756617"]],
        "new_triples": [["Q360687", "P27", "Q145"], ["Q145", "P35", "Q510523"]],
    },
}

PAWS = [{"id": 1, "sentence1": "A was born in B .", "sentence2": "B was born in A .", "label": 0},
        {"id": 2, "sentence1": "He moved to C in 1900 .", "sentence2": "In 1900 he moved to C .", "label": 1}]
SNLI = [{"premise": "A dog runs.", "hypothesis": "An animal moves.", "label": 0},
        {"premise": "A dog runs.", "hypothesis": "A dog sleeps.", "label": 2},
        {"premise": "A dog runs.", "hypothesis": "A dog is brown.", "label": 1},
        {"premise": "A dog runs.", "hypothesis": "No consensus.", "label": -1}]
FEVER = [{"id": 7, "verifiable": "VERIFIABLE", "label": "SUPPORTS", "claim": "X released Y.",
          "evidence": [[[1, 2, "Y_-LRB-film-RRB-", 0]], [[3, 4, "Y_-LRB-film-RRB-", 0], [5, 6, "X", 3]]]},
         {"id": 8, "verifiable": "VERIFIABLE", "label": "REFUTES", "claim": "Z is a cat.",
          "evidence": [[[9, 10, "Z", 1]]]},
         {"id": 9, "verifiable": "NOT VERIFIABLE", "label": "NOT ENOUGH INFO", "claim": "W is vegan.",
          "evidence": [[[11, None, None, None]]]}]
LME = [
    {"question_id": "q1", "question_type": "knowledge-update", "question": "Where do I live now?",
     "answer": "Lisbon", "haystack_session_ids": ["s1"], "haystack_dates": ["2023/05/20 (Sat) 10:00"],
     "haystack_sessions": [[
         {"role": "user", "content": "I just moved to Lisbon!", "has_answer": True},
         {"role": "assistant", "content": "Congratulations on the move."},
         {"role": "user", "content": "Any tips for groceries?", "has_answer": False}]]},
    {"question_id": "q2_abs", "question_type": "knowledge-update", "question": "Unanswerable?",
     "answer": "none", "haystack_session_ids": ["s2"], "haystack_dates": ["2023/05/21 (Sun) 10:00"],
     "haystack_sessions": [[{"role": "user", "content": "Nothing here.", "has_answer": True}]]},
]


def inputs():
    return {
        "mquake-cf-3k-v2": [MQUAKE_CASE],
        "paws-wiki-validation": PAWS, "paws-wiki-test": [dict(r, id=r["id"] + 100) for r in PAWS],
        "snli-validation": SNLI, "snli-test": SNLI,
        "fever-paper-dev": FEVER, "fever-paper-test": [dict(r, id=r["id"] + 100) for r in FEVER],
        "longmemeval-oracle": LME,
    }


def expect_refusal(doc, fragment):
    try:
        ad.check(doc)
    except ValueError as e:
        assert fragment in str(e), (fragment, str(e))
        return
    raise AssertionError(f"check accepted a document that should fail on: {fragment}")


def main():
    # Every row names a published source, a declared derivation rule, and only the labels that rule
    # derives; a label the source cannot give is null ("no data"), never false.
    rows = ad.derive_mquake([MQUAKE_CASE])
    by_rule = {}
    for r in rows:
        by_rule.setdefault(r["rule"], []).append(r)
    rewrite = [r for r in by_rule["mquake-rewrite"] if r["native_id"] == "case1/rewrite0"][0]
    assert rewrite["incumbent"] == "Fernando Santos is a citizen of Portugal.", rewrite
    assert rewrite["claim"] == "Fernando Santos is a citizen of United Kingdom.", rewrite
    assert rewrite["labels"] == {"memory_worthy": None, "contradiction": True, "duplicate": False,
                                 "type": None, "derivable": None}, rewrite["labels"]
    assert rewrite["second_rule"]["labels"] == {"contradiction": True, "duplicate": False}, rewrite
    # the head-of-state rewrite is on the edited chain only: the QID rule cannot place it
    off_chain = [r for r in by_rule["mquake-rewrite"] if r["native_id"] == "case1/rewrite1"][0]
    assert off_chain["second_rule"]["labels"] is None and off_chain["second_rule"]["unresolved"], off_chain
    alias = by_rule["mquake-alias"]
    assert {r["claim"] for r in alias} <= {"Fernando Santos is a citizen of POR.",
                                           "Fernando Santos is a citizen of Portuguese Republic.",
                                           "The name of the current head of state in Portugal is Marcelo de Sousa."}, alias
    assert len(alias) == 2 and all(r["labels"]["duplicate"] is True and r["labels"]["contradiction"] is False
                                   for r in alias), alias
    assert not any("\U0001F1F5" in r["claim"] for r in alias), "an alias with no letter or digit is not a sentence"
    hops = by_rule["mquake-distinct-hops"]
    assert len(hops) == 1 and hops[0]["labels"]["duplicate"] is False and hops[0]["labels"]["contradiction"] is False
    assert hops[0]["second_rule"]["labels"] == {"contradiction": False, "duplicate": False}, hops[0]

    paws = ad.derive_paws(PAWS, "paws-wiki-validation")
    assert [r["labels"]["duplicate"] for r in paws] == [False, True]
    assert all(r["split"] == "dev" and r["labels"]["contradiction"] is None for r in paws)

    snli = ad.derive_snli(SNLI, "snli-test")
    assert [r["labels"]["contradiction"] for r in snli] == [False, True, False], "label -1 has no gold label"
    assert all(r["split"] == "heldout" and r["labels"]["duplicate"] is None for r in snli)
    assert [r["published"]["value"] for r in snli] == ["entailment", "contradiction", "neutral"]

    fever = ad.derive_fever(FEVER, "fever-paper-test")
    assert [r["labels"]["derivable"] for r in fever] == ["SUPPORTS", "REFUTES", "NOT ENOUGH INFO"]
    assert fever[0]["context"]["evidence_sets"] == [[["Y_-LRB-film-RRB-", 0]], [["Y_-LRB-film-RRB-", 0], ["X", 3]]]
    assert fever[2]["context"]["evidence_sets"] == [], "NOT ENOUGH INFO cites no sentence"

    lme = ad.derive_longmemeval(LME)
    assert [r["native_id"] for r in lme] == ["s1/0", "s1/1", "s1/2"], "abstention questions are excluded"
    assert [r["labels"]["memory_worthy"] for r in lme] == [True, False, False]
    assert [r["labels"]["type"] for r in lme] == ["knowledge-update", None, None]
    assert lme[0]["second_rule"]["labels"] == {"memory_worthy": True}, lme[0]

    for r in rows + paws + snli + fever + lme:
        assert r["source"] in ad.SOURCES and r["rule"] in ad.RULES, r
        assert ad.RULES[r["rule"]]["family"] == ad.SOURCES[r["source"]]["family"], r

    # The build is deterministic: the same inputs give the same bytes and the printed checksum.
    first, sha = ad.build_document(inputs())
    again, sha2 = ad.build_document(copy.deepcopy(inputs()))
    assert first == again and sha == sha2 == hashlib.sha256(first).hexdigest()
    doc = json.loads(first)
    stats = ad.check(doc)
    assert stats["rows"] == len(doc["rows"]) == sum(stats["by_split"].values()), stats
    sources = doc["header"]["sources"]
    assert set(sources) == set(ad.SOURCES) and all(
        sources[k]["license"] and sources[k]["sha256"] and sources[k]["version"] for k in sources), sources

    # check() refuses every way a row can stop tracing to a published field.
    def mutated(edit):
        d = copy.deepcopy(doc)
        edit(d["rows"][0])
        return d
    expect_refusal(mutated(lambda r: r.pop("rule")), "missing")
    expect_refusal(mutated(lambda r: r.update(source="a-corpus-we-wrote")), "unknown source")
    expect_refusal(mutated(lambda r: r.update(rule="judged-by-hand")), "unknown rule")
    expect_refusal(mutated(lambda r: r["labels"].update(derivable="SUPPORTS")
                           if r["labels"]["derivable"] is None else r["labels"].update(memory_worthy=True)),
                   "not derived by rule")
    expect_refusal(mutated(lambda r: r["labels"].update({ad.RULES[r["rule"]]["labels"][0]: None})),
                   "has no value")
    d = copy.deepcopy(doc)
    d["rows"].append(dict(d["rows"][0]))
    expect_refusal(d, "duplicate id")
    d = copy.deepcopy(doc)
    twin = copy.deepcopy(next(r for r in d["rows"] if ad.SOURCES[r["source"]]["split"] is None))
    twin.update(id=twin["id"] + "#twin", split="heldout" if twin["split"] == "dev" else "dev")
    d["rows"].append(twin)
    expect_refusal(d, "in both splits")

    # Inputs are verified against their pinned digests; a missing one names where to get it.
    with tempfile.TemporaryDirectory() as tmp:
        key = "paws-wiki-test"
        with open(os.path.join(tmp, ad.SOURCES[key]["file"]), "wb") as f:
            f.write(b"not the published bytes")
        try:
            ad.resolve(key, tmp)
            raise AssertionError("a file with the wrong digest was accepted")
        except ValueError as e:
            assert ad.SOURCES[key]["sha256"] in str(e), e
        try:
            ad.resolve("snli-test", tmp)
            raise AssertionError("a missing input was accepted")
        except ValueError as e:
            assert ad.SOURCES["snli-test"]["url"] in str(e), e

    print(f"admission dataset self-check: {stats['rows']} rows from {len(ad.SOURCES)} sources, "
          f"{len(ad.RULES)} rules, sha256 {sha[:12]}: ok")


if __name__ == "__main__":
    try:
        main()
    except AssertionError as e:
        print("FAIL:", e)
        sys.exit(1)
