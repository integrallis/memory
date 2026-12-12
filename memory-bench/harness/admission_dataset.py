#!/usr/bin/env python3
"""The labelled admission dataset (#35), derived mechanically from published data only.

Admission asks of a candidate claim: is it memory-worthy, does it contradict the incumbent memory,
does it duplicate it, which type is it, and can it be derived from an authoritative source. Every
label in this set is a field a published dataset states; no label is a judgement made here, and a
label a source cannot give is null ("no data"), never false. Protocol, sources, licenses, rules,
statistics and the held-out split: ADMISSION-DATASET.md beside this file.

    python3 -I admission_dataset.py build --sources DIR [--fetch] --out FILE [--version admission-v1]
    python3 -I admission_dataset.py upgrade --input FROZEN_V1 --out V2_FILE
    python3 -I admission_dataset.py check FILE [--expect SHA256]
    python3 -I admission_dataset.py stats FILE

`build` reads the pinned inputs from DIR (downloading the missing ones with --fetch), verifies each
against its SHA-256, writes the set and prints its SHA-256. `check` validates the schema and the
checksum of a built set and prints its statistics; `stats` prints them as the Markdown tables the
README carries. Standard library only, except pyarrow for the two parquet inputs (it comes with
`datasets`, which the harness already installs). Run with -I: it reads downloaded files.
"""
import argparse
import hashlib
import json
import os
import re
import sys
import urllib.request

LEGACY_VERSION = "admission-v1"
VERSION = "admission-v2"
SEED = "admission-v1"
LABELS = ("memory_worthy", "contradiction", "duplicate", "type", "derivable")
DEV_CAP = 100  # rows per (source, rule, split, label stratum)
HELDOUT_CAP = 400
DEV_PERCENT = 20  # sources with no published split: grouped hash split, 20% dev
SECOND_RULE_MODULUS = 10  # one row in ten carries the second rule's labels
ROW_KEYS = ("id", "source", "rule", "split", "group", "native_id", "incumbent", "claim", "context",
            "published", "labels", "second_rule")

# The SHA-256 of the set `build` writes from the pinned inputs below; `check` compares against it.
LEGACY_SHA256 = "a8fd062e56a31a4d3343e4a636f153ee67c071e2bec61f980412d1fd293196b0"
EXPECTED_SHA256 = "dd1392392e1dba6420c59fd738f8c24b27ba6e87b523d1d934ecd1b9a85e6dee"
EVALUATION_RESTRICTIONS = ["MemoryAgentBench/Conflict_Resolution", "LongMemEval-S"]

_MQUAKE = "https://raw.githubusercontent.com/princeton-nlp/MQuAKE/fb43dadc2d8cd19d08ce81c63d957b59deb3f3cd"
_HF = "https://huggingface.co/datasets"
_PAWS_REV = "161ece9501cf0a11f3e48bd356eaa82de46d6a09"
_SNLI_REV = "cdb5c3d5eed6ead6e5a341c8e56e669bb666725b"
_LME_REV = "2ec2a557f339b6c0369619b1ed5793734cc87533"
_PAWS_LICENSE = ("PAWS terms: \"may be freely used for any purpose, although acknowledgement of "
                 "Google LLC as the data source would be appreciated\" (dataset card)")
_FEVER_LICENSE = "CC BY-SA 3.0 (Wikipedia-derived annotations; FEVER license text on the dataset card)"


def _source(family, file, url, sha256, license, version, split):
    return {"family": family, "file": file, "url": url, "sha256": sha256, "license": license,
            "version": version, "split": split}


SOURCES = {
    "mquake-cf-3k-v2": _source(
        "mquake", "MQuAKE-CF-3k-v2.json", f"{_MQUAKE}/datasets/MQuAKE-CF-3k-v2.json",
        "f82091cbb668cef8f2537f79f1768af1840184450b347ff8c344336090ddc71e", "MIT",
        "github.com/princeton-nlp/MQuAKE commit fb43dadc2d8cd19d08ce81c63d957b59deb3f3cd, "
        "datasets/MQuAKE-CF-3k-v2.json", None),
    "paws-wiki-validation": _source(
        "paws", "paws-validation.parquet",
        f"{_HF}/google-research-datasets/paws/resolve/{_PAWS_REV}/labeled_final/validation-00000-of-00001.parquet",
        "7760d829453764ba342a6f562809a8ed21c2c3eec3fd9ffa544089f145d42f6d", _PAWS_LICENSE,
        f"huggingface.co/datasets/google-research-datasets/paws revision {_PAWS_REV}, labeled_final/validation",
        "dev"),
    "paws-wiki-test": _source(
        "paws", "paws-test.parquet",
        f"{_HF}/google-research-datasets/paws/resolve/{_PAWS_REV}/labeled_final/test-00000-of-00001.parquet",
        "ae342ff12bb84b84b95f468abf5db6cb7c7bd578271299fe9c99be75b8132f4d", _PAWS_LICENSE,
        f"huggingface.co/datasets/google-research-datasets/paws revision {_PAWS_REV}, labeled_final/test",
        "heldout"),
    "snli-validation": _source(
        "snli", "snli-validation.parquet",
        f"{_HF}/stanfordnlp/snli/resolve/{_SNLI_REV}/plain_text/validation-00000-of-00001.parquet",
        "00f5ed8deaed007fef3022f0215b287efbab815b1bb31ac3f3ff4f4129d41ffe", "CC BY-SA 4.0",
        f"huggingface.co/datasets/stanfordnlp/snli revision {_SNLI_REV}, plain_text/validation", "dev"),
    "snli-test": _source(
        "snli", "snli-test.parquet",
        f"{_HF}/stanfordnlp/snli/resolve/{_SNLI_REV}/plain_text/test-00000-of-00001.parquet",
        "4696deda851c4d2385f26b58f2e13f9ed9f08ea7b42a3f4c2b97a9d08448878c", "CC BY-SA 4.0",
        f"huggingface.co/datasets/stanfordnlp/snli revision {_SNLI_REV}, plain_text/test", "heldout"),
    "fever-paper-dev": _source(
        "fever", "fever-paper_dev.jsonl", "https://fever.ai/download/fever/paper_dev.jsonl",
        "41158707810008747946bf23471e82df53e77a513524b9e3ec1c2e674ef5ef8c", _FEVER_LICENSE,
        "FEVER 1.0 paper_dev.jsonl as served by fever.ai (no release tag; identified by its SHA-256)",
        "dev"),
    "fever-paper-test": _source(
        "fever", "fever-paper_test.jsonl", "https://fever.ai/download/fever/paper_test.jsonl",
        "fb7b0280a0adc2302bbb29bfb7af37274fa585de3171bcf908f180642d11d88e", _FEVER_LICENSE,
        "FEVER 1.0 paper_test.jsonl as served by fever.ai (no release tag; identified by its SHA-256)",
        "heldout"),
    "longmemeval-oracle": _source(
        "longmemeval", "longmemeval_oracle",
        f"{_HF}/xiaowu0162/longmemeval/resolve/{_LME_REV}/longmemeval_oracle",
        "821a2034d219ab45846873dd14c14f12cfe7776e73527a483f9dac095d38620c", "MIT",
        f"huggingface.co/datasets/xiaowu0162/longmemeval revision {_LME_REV}, longmemeval_oracle "
        "(the digest DatasetSource pins for longmemeval-oracle)", None),
}

RULES = {
    "mquake-rewrite": {
        "family": "mquake", "labels": ["contradiction", "duplicate"],
        "text": "For each requested_rewrite (subject, relation_id), first occurrence: incumbent = "
                "prompt.format(subject) + ' ' + target_true.str + '.', claim = the same with "
                "target_new.str. MQuAKE states target_new as a counterfactual replacement of "
                "target_true for that subject and relation: contradiction = true, duplicate = false.",
        "second_rule": "Wikidata ids: the hop j whose orig.triples[j] is (s, relation_id, target_true.id) "
                       "and whose new_triples[j] is (s, relation_id, target_new.id); contradiction = the "
                       "object ids differ, duplicate = they are equal. Unresolved when the rewrite is not "
                       "on the original chain (it edits a hop only the counterfactual chain reaches).",
    },
    "mquake-alias": {
        "family": "mquake", "labels": ["contradiction", "duplicate"],
        "text": "For each single_hops entry (cloze, answer) with an answer_alias holding a letter or "
                "digit and differing from the answer, first occurrence of the cloze: incumbent = cloze "
                "+ ' ' + answer + '.', claim = cloze + ' ' + alias + '.', the alias picked by the "
                "smallest SHA-256 of seed, cloze and alias. MQuAKE states the alias names the same "
                "Wikidata entity: duplicate = true, contradiction = false.",
        "second_rule": None,
        "no_second_rule": "both sentences cite the same triple; no other field restates the alias",
    },
    "mquake-distinct-hops": {
        "family": "mquake", "labels": ["contradiction", "duplicate"],
        "text": "For consecutive single_hops j, j+1 of one case, first occurrence of the pair: "
                "incumbent = hop j's cloze + answer, claim = hop j+1's. They are different "
                "(subject, relation) triples of one chain: contradiction = false, duplicate = false.",
        "second_rule": "Wikidata ids: orig.triples[j] and orig.triples[j+1]; contradiction = same subject "
                       "and relation with a different object, duplicate = the same triple.",
    },
    "paws-label": {
        "family": "paws", "labels": ["duplicate"],
        "text": "incumbent = sentence1, claim = sentence2, duplicate = (label == 1), PAWS's human "
                "paraphrase label. Non-paraphrases share most words by construction.",
        "second_rule": None,
        "no_second_rule": "the release carries one label per pair; no annotator-level field",
    },
    "snli-gold-label": {
        "family": "snli", "labels": ["contradiction"],
        "text": "incumbent = premise, claim = hypothesis, contradiction = (label == 2), the gold "
                "(majority) label; label -1 (no gold label) is excluded. Entailment is not "
                "duplication, so duplicate is null.",
        "second_rule": None,
        "no_second_rule": "this release drops annotator_labels; the original Stanford archive that "
                          "carries them was not reachable (HTTP 403) when this set was built",
    },
    "fever-label": {
        "family": "fever", "labels": ["derivable"],
        "text": "claim = claim, derivable = label verbatim (SUPPORTS / REFUTES / NOT ENOUGH INFO) "
                "against the Wikipedia evidence the annotators cited; context.evidence_sets lists "
                "each evidence set as [page, sentence index] pairs (empty for NOT ENOUGH INFO). "
                "The sentence text lives in FEVER's wiki-pages dump, which this build does not fetch.",
        "second_rule": None,
        "no_second_rule": "one label per claim; the 'verifiable' field restates it",
    },
    "longmemeval-has-answer": {
        "family": "longmemeval", "labels": ["memory_worthy", "type"],
        "text": "Every turn of every evidence session of every non-abstention question (question_id "
                "not ending in _abs), keyed by session id and turn index: claim = content, "
                "memory_worthy = has_answer (absent = false), type = the question_type of the "
                "question(s) citing it when memory_worthy, else null. False means 'not marked as "
                "evidence for a published question', not 'judged worthless'.",
        "second_rule": "Lexical: memory_worthy = the normalized gold answer (lowercase, alphanumeric "
                       "runs) occurs in the normalized turn. It measures how much of has_answer a "
                       "string match recovers, not an independent annotation.",
    },
}


# ----------------------------------------------------------------------------------------------
# helpers

def _sha(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _order(*parts):
    return _sha(":".join([SEED] + [str(p) for p in parts]))


def _hash_split(group):
    return "dev" if int(_order("split", group), 16) % 100 < DEV_PERCENT else "heldout"


def _labels(**given):
    return {k: given.get(k) for k in LABELS}


def _row(source, rule, split, group, native_id, incumbent, claim, published, labels, context=None,
         second_rule=None):
    return {"id": f"{source}:{rule}:{native_id}", "source": source, "rule": rule, "split": split,
            "group": group, "native_id": native_id, "incumbent": incumbent, "claim": claim,
            "context": context, "published": published, "labels": labels, "second_rule": second_rule}


def _second(labels=None, unresolved=None):
    return {"labels": labels, "unresolved": unresolved}


def _note(notes, key, n=1):
    if notes is not None:
        notes[key] = notes.get(key, 0) + n


def _alnum(text):
    return any(ch.isalnum() for ch in text)


def _normalize(text):
    return " ".join(re.findall(r"[0-9a-z]+", str(text).lower()))


# ----------------------------------------------------------------------------------------------
# derivations, one per published source family

def derive_mquake(cases, source="mquake-cf-3k-v2", notes=None):
    rows, seen = [], set()
    for case in cases:
        cid = case["case_id"]
        orig, new = case["orig"]["triples"], case["orig"]["new_triples"]
        for i, rw in enumerate(case["requested_rewrite"]):
            key = ("rewrite", rw["subject"], rw["relation_id"])
            if key in seen:
                _note(notes, "mquake-rewrite repeated in a later case")
                continue
            seen.add(key)
            cloze = rw["prompt"].format(rw["subject"])
            hop = [j for j in range(min(len(orig), len(new)))
                   if orig[j][1] == rw["relation_id"] and new[j][1] == rw["relation_id"]
                   and orig[j][0] == new[j][0] and orig[j][2] == rw["target_true"]["id"]
                   and new[j][2] == rw["target_new"]["id"]]
            if hop:
                same = orig[hop[0]][2] == new[hop[0]][2]
                second = _second({"contradiction": not same, "duplicate": same})
            else:
                second = _second(unresolved="rewrite not on the original chain")
            rows.append(_row(
                source, "mquake-rewrite", _hash_split(f"mquake:{cloze}"), f"mquake:{cloze}",
                f"case{cid}/rewrite{i}", f"{cloze} {rw['target_true']['str']}.",
                f"{cloze} {rw['target_new']['str']}.",
                {"field": f"requested_rewrite[{i}].target_true/target_new",
                 "value": [rw["target_true"]["id"], rw["target_new"]["id"]]},
                _labels(contradiction=True, duplicate=False),
                {"relation_id": rw["relation_id"]}, second))
        hops = case["single_hops"]
        for j, h in enumerate(hops):
            key = ("alias", h["cloze"])
            if key in seen:
                continue
            aliases = [a for a in h.get("answer_alias") or []
                       if _alnum(a) and a.casefold() != h["answer"].casefold()]
            if not aliases:
                _note(notes, "mquake-alias hop with no usable alias")
                continue
            seen.add(key)
            alias = min(aliases, key=lambda a: _order("alias", h["cloze"], a))
            rows.append(_row(
                source, "mquake-alias", _hash_split(f"mquake:{h['cloze']}"), f"mquake:{h['cloze']}",
                f"case{cid}/hop{j}/alias{h['answer_alias'].index(alias)}",
                f"{h['cloze']} {h['answer']}.", f"{h['cloze']} {alias}.",
                {"field": f"single_hops[{j}].answer_alias", "value": alias},
                _labels(contradiction=False, duplicate=True)))
        for j in range(len(hops) - 1):
            a, b = hops[j], hops[j + 1]
            key = ("hops", a["cloze"], a["answer"], b["cloze"], b["answer"])
            if key in seen:
                continue
            seen.add(key)
            if j + 1 < len(orig):
                t, u = orig[j], orig[j + 1]
                same_key = t[0] == u[0] and t[1] == u[1]
                second = _second({"contradiction": same_key and t[2] != u[2],
                                  "duplicate": same_key and t[2] == u[2]})
            else:
                second = _second(unresolved="no original triple for the hop")
            rows.append(_row(
                source, "mquake-distinct-hops", _hash_split(f"mquake:{a['cloze']}"),
                f"mquake:{a['cloze']}", f"case{cid}/hops{j}-{j + 1}",
                f"{a['cloze']} {a['answer']}.", f"{b['cloze']} {b['answer']}.",
                {"field": f"single_hops[{j}],single_hops[{j + 1}]", "value": "distinct triples"},
                _labels(contradiction=False, duplicate=False), None, second))
    return rows


def derive_paws(records, source, notes=None):
    split = SOURCES[source]["split"]
    return [_row(source, "paws-label", split, f"{source}:{r['id']}", str(r["id"]), r["sentence1"],
                 r["sentence2"], {"field": "label", "value": int(r["label"])},
                 _labels(duplicate=int(r["label"]) == 1))
            for r in records]


_SNLI_NAMES = {0: "entailment", 1: "neutral", 2: "contradiction"}


def derive_snli(records, source, notes=None):
    split, rows = SOURCES[source]["split"], []
    for index, r in enumerate(records):
        label = int(r["label"])
        if label not in _SNLI_NAMES:
            _note(notes, f"{source} rows with no gold label (-1)")
            continue
        rows.append(_row(source, "snli-gold-label", split, f"{source}:{_sha(r['premise'])[:16]}",
                         str(index), r["premise"], r["hypothesis"],
                         {"field": "label", "value": _SNLI_NAMES[label]},
                         _labels(contradiction=label == 2)))
    return rows


def derive_fever(records, source, notes=None):
    split, rows = SOURCES[source]["split"], []
    for r in records:
        sets = []
        for evidence_set in r["evidence"]:
            pairs = [[e[2], e[3]] for e in evidence_set if e[2] is not None]
            if pairs and pairs not in sets:
                sets.append(pairs)
        rows.append(_row(source, "fever-label", split, f"{source}:{r['id']}", str(r["id"]), None,
                         r["claim"], {"field": "label", "value": r["label"]},
                         _labels(derivable=r["label"]), {"evidence_sets": sets}))
    return rows


def derive_longmemeval(entries, source="longmemeval-oracle", notes=None):
    turns = {}
    for e in entries:
        if e["question_id"].endswith("_abs"):
            _note(notes, "longmemeval abstention questions excluded")
            continue
        for sid, date, session in zip(e["haystack_session_ids"], e["haystack_dates"],
                                      e["haystack_sessions"]):
            for t, turn in enumerate(session):
                native = f"{sid}/{t}"
                worthy = bool(turn.get("has_answer"))
                entry = turns.get(native)
                if entry is None:
                    turns[native] = entry = {"sid": sid, "t": t, "date": date, "turn": turn,
                                             "worthy": worthy, "types": set()}
                elif entry["worthy"] != worthy or entry["turn"]["content"] != turn["content"]:
                    raise ValueError(f"longmemeval turn {native} differs between questions")
                else:
                    _note(notes, "longmemeval turns shared by two questions (kept once)")
                if worthy:
                    entry["types"].add(e["question_type"])
    rows = []
    for native, x in turns.items():
        kind = "|".join(sorted(x["types"])) if x["worthy"] else None
        rows.append(_row(
            source, "longmemeval-has-answer", _hash_split(f"lme:{x['sid']}"), f"lme:{x['sid']}",
            native, None, x["turn"]["content"],
            {"field": "has_answer", "value": x["worthy"]},
            _labels(memory_worthy=x["worthy"], type=kind),
            {"session_id": x["sid"], "turn": x["t"], "role": x["turn"]["role"], "date": x["date"]}))
    # the lexical second rule: does the answer of a question citing this session occur in the turn?
    answers = {}
    for e in entries:
        if not e["question_id"].endswith("_abs"):
            for sid in e["haystack_session_ids"]:
                answers.setdefault(sid, set()).add(_normalize(e["answer"]))
    for r in rows:
        text = _normalize(r["claim"])
        hit = any(a and a in text for a in answers.get(r["context"]["session_id"], ()))
        r["second_rule"] = _second({"memory_worthy": hit})
    return rows


DERIVE = {"mquake": derive_mquake, "paws": derive_paws, "snli": derive_snli, "fever": derive_fever,
          "longmemeval": derive_longmemeval}


# ----------------------------------------------------------------------------------------------
# selection, document, check

def _stratum(row):
    return (row["source"], row["rule"], row["split"], json.dumps(row["labels"], sort_keys=True))


def select(rows):
    """Caps every (source, rule, split, label) stratum, taking rows in seeded-hash order."""
    strata = {}
    for r in rows:
        strata.setdefault(_stratum(r), []).append(r)
    chosen, pools = [], {}
    for key in sorted(strata):
        cap = DEV_CAP if key[2] == "dev" else HELDOUT_CAP
        ranked = sorted(strata[key], key=lambda r: _order("select", r["id"]))
        pools["|".join(key)] = {"available": len(ranked), "taken": min(cap, len(ranked))}
        chosen.extend(ranked[:cap])
    for r in chosen:
        if r["second_rule"] is not None and int(_order("second", r["id"]), 16) % SECOND_RULE_MODULUS:
            r["second_rule"] = None
    chosen.sort(key=lambda r: (r["split"], r["source"], r["rule"], _order("select", r["id"])))
    return chosen, pools


def build_document(inputs, version=VERSION):
    """inputs: source key -> parsed records. Returns (bytes, sha256)."""
    rows, notes = [], {}
    for key in SOURCES:
        rows.extend(DERIVE[SOURCES[key]["family"]](inputs[key], key, notes=notes))
    chosen, pools = select(rows)
    header = {
        "dataset": LEGACY_VERSION, "seed": SEED, "labels": list(LABELS),
        "caps": {"dev": DEV_CAP, "heldout": HELDOUT_CAP, "per": "source, rule, split, label stratum"},
        "dev_percent_where_no_published_split": DEV_PERCENT,
        "second_rule_sample": f"1 in {SECOND_RULE_MODULUS} by seeded hash of the row id",
        "sources": {k: {f: v[f] for f in ("family", "url", "sha256", "license", "version", "split")}
                    for k, v in SOURCES.items()},
        "rules": RULES, "pools": pools, "exclusions": dict(sorted(notes.items())),
    }
    document = {"header": header, "rows": chosen}
    if version == VERSION:
        document = deduplicated(document)
    elif version != LEGACY_VERSION:
        raise ValueError(f"unknown dataset version: {version}")
    return encode(document)


def encode(document):
    """Keep the frozen v1 serialization, including its trailing newline."""
    head = json.dumps(document["header"], ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    body = ",\n".join(json.dumps(r, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
                      for r in document["rows"])
    data = ('{"header":' + head + ',\n"rows":[\n' + body + "\n]}\n").encode("utf-8")
    return data, hashlib.sha256(data).hexdigest()


def deduplicated(legacy):
    """V2 preserves held-out rows and drops dev rows sharing exact claim/incumbent text (#618).

    Selection and labels remain unchanged. There is no refill after exclusion: the class-count
    changes are explicit exclusions rather than a new sampling of the strata.
    """
    check(legacy)
    if legacy["header"]["dataset"] != LEGACY_VERSION:
        raise ValueError("deduplication requires admission-v1")
    heldout = {r[key] for r in legacy["rows"] if r["split"] == "heldout"
               for key in ("claim", "incumbent") if r[key]}
    removed = [r for r in legacy["rows"] if r["split"] == "dev"
               and any(r[key] in heldout for key in ("claim", "incumbent"))]
    removed_ids = {r["id"] for r in removed}
    rows = [r for r in legacy["rows"] if r["id"] not in removed_ids]
    header = dict(legacy["header"], dataset=VERSION,
                  derived_from={"dataset": LEGACY_VERSION, "sha256": encode(legacy)[1]},
                  evaluation_restrictions=EVALUATION_RESTRICTIONS.copy(),
                  text_isolation="exact claim/incumbent text across sources; heldout retained; no refill")
    header["exclusions"] = dict(header["exclusions"], cross_split_dev_rows=len(removed))
    # Preserve the original pool counts but state how many rows actually survive per stratum.
    retained = {}
    for row in rows:
        key = "|".join(_stratum(row))
        retained[key] = retained.get(key, 0) + 1
    header["pools"] = {k: dict(v, retained=retained.get(k, 0)) for k, v in header["pools"].items()}
    return {"header": header, "rows": rows}


def check(doc):
    """Validates a built set (parsed JSON). Raises ValueError; returns statistics."""
    if isinstance(doc, (bytes, str)):
        doc = json.loads(doc)
    rows = doc.get("rows")
    if not isinstance(rows, list) or not rows:
        raise ValueError("no rows")
    header = doc.get("header") or {}
    version = header.get("dataset")
    if version not in (LEGACY_VERSION, VERSION):
        raise ValueError(f"unknown dataset version: {version}")
    if version == VERSION and header.get("evaluation_restrictions") != EVALUATION_RESTRICTIONS:
        raise ValueError("missing or changed evaluation restrictions")
    for key, src in (header.get("sources") or {}).items():
        if key not in SOURCES or src.get("sha256") != SOURCES[key]["sha256"]:
            raise ValueError(f"header names unknown source or digest: {key}")
    ids, group_split, text_split = set(), {}, {}
    stats = {"rows": len(rows), "by_split": {}, "counts": {}, "second_rule": {}}
    for n, r in enumerate(rows):
        where = f"row {n} ({r.get('id')})"
        missing = [k for k in ROW_KEYS if k not in r]
        if missing or set(r) - set(ROW_KEYS):
            raise ValueError(f"{where}: missing {missing} / extra {sorted(set(r) - set(ROW_KEYS))}")
        if r["source"] not in SOURCES:
            raise ValueError(f"{where}: unknown source {r['source']!r}")
        if r["rule"] not in RULES:
            raise ValueError(f"{where}: unknown rule {r['rule']!r}")
        rule = RULES[r["rule"]]
        if rule["family"] != SOURCES[r["source"]]["family"]:
            raise ValueError(f"{where}: rule {r['rule']} does not apply to {r['source']}")
        if r["split"] not in ("dev", "heldout"):
            raise ValueError(f"{where}: split {r['split']!r}")
        published = SOURCES[r["source"]]["split"]
        if published is not None and r["split"] != published:
            raise ValueError(f"{where}: published split is {published}")
        if r["id"] in ids:
            raise ValueError(f"{where}: duplicate id")
        ids.add(r["id"])
        if group_split.setdefault(r["group"], r["split"]) != r["split"]:
            raise ValueError(f"{where}: group {r['group']!r} in both splits")
        if not isinstance(r["claim"], str) or not r["claim"]:
            raise ValueError(f"{where}: empty claim")
        if r["incumbent"] is not None and not isinstance(r["incumbent"], str):
            raise ValueError(f"{where}: incumbent must be text or null")
        if version == VERSION:
            for text in (r["claim"], r["incumbent"]):
                if text and text_split.setdefault(text, r["split"]) != r["split"]:
                    raise ValueError(f"{where}: text in both splits")
        if not isinstance(r["published"], dict) or set(r["published"]) != {"field", "value"}:
            raise ValueError(f"{where}: published must name the field and its value")
        labels = r["labels"]
        if not isinstance(labels, dict) or set(labels) != set(LABELS):
            raise ValueError(f"{where}: labels must be exactly {LABELS}")
        for name in LABELS:
            value = labels[name]
            if name not in rule["labels"]:
                if value is not None:
                    raise ValueError(f"{where}: label {name} not derived by rule {r['rule']}")
            elif name == "type":
                if (value is not None) != (labels["memory_worthy"] is True):
                    raise ValueError(f"{where}: type has no value / is set off a memory-worthy row")
            elif value is None:
                raise ValueError(f"{where}: label {name} has no value")
        second = r["second_rule"]
        if second is not None:
            if rule["second_rule"] is None or set(second) != {"labels", "unresolved"}:
                raise ValueError(f"{where}: second_rule malformed or not declared by the rule")
            s = stats["second_rule"].setdefault(r["rule"], {"sampled": 0, "unresolved": 0,
                                                            "agree": 0, "confusion": {}})
            s["sampled"] += 1
            if second["labels"] is None:
                s["unresolved"] += 1
            else:
                mine = {k: labels[k] for k in second["labels"]}
                s["agree"] += mine == second["labels"]
                cell = f"{json.dumps(mine, sort_keys=True)} -> {json.dumps(second['labels'], sort_keys=True)}"
                s["confusion"][cell] = s["confusion"].get(cell, 0) + 1
        stats["by_split"][r["split"]] = stats["by_split"].get(r["split"], 0) + 1
        declared = {k: labels[k] for k in rule["labels"]}
        cell = "|".join([r["split"], r["source"], r["rule"], json.dumps(declared, sort_keys=True)])
        stats["counts"][cell] = stats["counts"].get(cell, 0) + 1
    for split in ("dev", "heldout"):
        listing = "\n".join(sorted(r["id"] for r in rows if r["split"] == split))
        stats[f"{split}_ids_sha256"] = _sha(listing)
    return stats


# ----------------------------------------------------------------------------------------------
# inputs

def resolve(key, directory, fetch=False):
    """Path of the pinned input `key` under `directory`, verified against its SHA-256."""
    src = SOURCES[key]
    path = os.path.join(directory, src["file"])
    if not os.path.isfile(path):
        if not fetch:
            raise ValueError(f"{key}: {path} is absent; fetch {src['url']} (or pass --fetch)")
        partial = path + ".partial"
        urllib.request.urlretrieve(src["url"], partial)
        os.replace(partial, path)
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    if digest.hexdigest() != src["sha256"]:
        raise ValueError(f"{key}: {path} has sha256 {digest.hexdigest()}, expected {src['sha256']}")
    return path


def read(key, path):
    if path.endswith(".parquet"):
        import pyarrow.parquet  # only the two parquet inputs need it
        return pyarrow.parquet.read_table(path).to_pylist()
    if path.endswith(".jsonl"):
        with open(path, encoding="utf-8") as f:
            return [json.loads(line) for line in f if line.strip()]
    with open(path, encoding="utf-8") as f:
        return json.load(f)


# ----------------------------------------------------------------------------------------------
# reporting

def markdown(doc, stats):
    out = ["| split | source | rule | labels | rows | available |", "|---|---|---|---|---|---|"]
    pools = doc["header"]["pools"]
    for cell in sorted(stats["counts"]):
        split, source, rule, declared = cell.split("|", 3)
        full = None
        for key, pool in pools.items():
            src, rl, s, lab = key.split("|", 3)
            if (s, src, rl) == (split, source, rule) and \
                    {k: v for k, v in json.loads(lab).items() if k in RULES[rule]["labels"]} == json.loads(declared):
                full = (full or 0) + pool["available"]
        out.append(f"| {split} | {source} | {rule} | `{declared}` | {stats['counts'][cell]} | {full} |")
    out += ["", f"Total: {stats['rows']} rows; " + ", ".join(
        f"{k} {v}" for k, v in sorted(stats["by_split"].items())) + ".", "",
        f"Held-out ids (sorted, newline-joined) sha256 `{stats['heldout_ids_sha256']}`; "
        f"dev ids sha256 `{stats['dev_ids_sha256']}`.", "",
        "| rule | sampled | unresolved | agree | agreement | confusion (primary -> second) |",
        "|---|---|---|---|---|---|"]
    for rule, s in sorted(stats["second_rule"].items()):
        resolved = s["sampled"] - s["unresolved"]
        rate = f"{s['agree'] / resolved:.3f}" if resolved else "n/a"
        confusion = "; ".join(f"`{k}`: {v}" for k, v in sorted(s["confusion"].items()))
        out.append(f"| {rule} | {s['sampled']} | {s['unresolved']} | {s['agree']} | {rate} | {confusion} |")
    out += ["", "Exclusions: " + "; ".join(f"{k}: {v}" for k, v in doc["header"]["exclusions"].items())]
    return "\n".join(out)


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    sub = parser.add_subparsers(dest="command", required=True)
    b = sub.add_parser("build")
    b.add_argument("--sources", required=True)
    b.add_argument("--fetch", action="store_true")
    b.add_argument("--out", required=True)
    b.add_argument("--version", choices=(LEGACY_VERSION, VERSION), default=VERSION)
    u = sub.add_parser("upgrade", help="derive v2 from the digest-verified frozen v1 file")
    u.add_argument("--input", required=True)
    u.add_argument("--out", required=True)
    c = sub.add_parser("check")
    c.add_argument("file")
    c.add_argument("--expect", default=None)
    s = sub.add_parser("stats")
    s.add_argument("file")
    args = parser.parse_args(argv)
    if args.command in ("build", "upgrade"):
        if args.command == "build":
            inputs = {key: read(key, resolve(key, args.sources, args.fetch)) for key in SOURCES}
            data, sha = build_document(inputs, args.version)
        else:
            with open(args.input, "rb") as f:
                legacy = f.read()
            if hashlib.sha256(legacy).hexdigest() != LEGACY_SHA256:
                raise ValueError("upgrade requires the frozen admission-v1 SHA-256 " + LEGACY_SHA256)
            if os.path.realpath(args.input) in (os.path.realpath(args.out), os.path.realpath(args.out + ".partial")):
                raise ValueError("upgrade must preserve the v1 input; choose another output path")
            data, sha = encode(deduplicated(json.loads(legacy)))
        stats = check(data)
        with open(args.out + ".partial", "wb") as f:
            f.write(data)
        os.replace(args.out + ".partial", args.out)
        print(json.dumps({"rows": stats["rows"], "by_split": stats["by_split"]}))
        print(f"sha256 {sha}  {os.path.basename(args.out)}")
        return 0
    with open(args.file, "rb") as f:
        data = f.read()
    stats = check(data)
    if args.command == "stats":
        print(markdown(json.loads(data), stats))
        return 0
    sha = hashlib.sha256(data).hexdigest()
    expected = args.expect
    if expected is None:
        expected = LEGACY_SHA256 if json.loads(data)["header"]["dataset"] == LEGACY_VERSION else EXPECTED_SHA256
    print(json.dumps(stats, indent=1, sort_keys=True))
    print(f"sha256 {sha}  {os.path.basename(args.file)}")
    if expected and sha != expected:
        print(f"FAIL: expected sha256 {expected}")
        return 1
    if not expected:
        print("FAIL: no expected sha256 recorded")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
