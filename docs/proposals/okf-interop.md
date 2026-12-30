# OKF interchange and reviewable memory

Memory imports and exports Markdown knowledge bundles through its OKF surface. The format is an
interchange boundary; importing a file does not make its author metadata an authorization credential.
This page replaces the early interop proposal with the current operational references.

Use the [OKF import guide](../okf-import.md) for import, conflict and validation behavior, and the
[projection format](../projection-format.md) for the `MEMORY.md` index, topic files and write-back.
The [REST API](../rest-api.md) and [CLI](../cli/README.md) expose these operations.

Admission decisions and verification events are governed records. The
[journal format](../journal-format.md) explains the audit representation and redaction, while
[attested computation](../attested-computation.md) distinguishes a declared attestation from a
validated one. A readable file or a source citation alone does not prove a claim true.

Round-trip validation checks the exported bundle's format and the supported mapping. It does not
establish that arbitrary imported bundles are lossless representations of every Memory record,
nor that file-level version control enforces Memory's access or temporal contracts.
