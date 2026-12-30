# Temporal records and derived indexes

This page retains the useful design distinctions from an early temporal-database proposal.
It describes Memory's current contracts; it is not a claim of equivalence to another database.

## Records and indexes

A `MemoryRecord` carries content, metadata and temporal validity. A document store holds its
encoded form; retrieval indexes are rebuilt from stored records. The admission journal records
decisions and has its own [durability and redaction contract](../journal-format.md). It is not
interchangeable with a complete record backup.

## Temporal reads

Valid time answers when a claim held. Transaction time answers when the store knew that reading.
The [REST API](../rest-api.md) exposes historical queries and claim history. Superseding a claim
retains its earlier reading; erasing it removes it from historical retrieval as well.

## Predicate cardinality

Cardinality belongs to a predicate's declared schema, rather than an extractor's guess on an
individual record. `MemoryStore` consults the configured `PredicateVocabulary` when deciding
whether a new reading can displace an incumbent. See [predicate vocabulary](predicate-vocabulary.md)
and [relation wordings](../relation-wordings.md).

## Erasure

Forget and erase have different contracts. Forget changes relevance with a reviewable selection;
erase tracks a deletion obligation and its purge state. See [the API](../rest-api.md) and
[derived-memory erasure](derived-memory-erasure.md). A certificate must describe the stores and
copies actually covered. Unsupported session or tier coverage is refused before selective
record erasure mutates anything.

## Evidence

Temporal correctness scenarios and storage contract tests establish behavior. Published retrieval
measurements, their configuration and limitations are collected in [the evidence page](../evidence.md).
