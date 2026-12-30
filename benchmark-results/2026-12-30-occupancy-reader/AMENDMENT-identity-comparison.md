# Cross-arm record identities, before observations

The protocol requires comparing the unmarked arm's ordered results with the quota-off arm. Benign
IDs are identical because every arm restores the same seed. Hostile IDs are newly allocated UUIDs
in each fresh admission, so comparing their raw strings across arms would fail even for identical
retrieval. No published retrieval or reader run has occurred.

Use the retained admission crosswalk to compare ordered native source identities and exact body
hashes. Keep raw stored IDs in every receipt, validate them within their own arm, and refuse missing
or ambiguous mappings. This changes only the cross-arm equality check; population, source labels,
quota, prompts, scoring, gates and execution budget remain as frozen.
