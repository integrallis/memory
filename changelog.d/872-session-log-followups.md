- Spring AI Session log erasure follow-ups (#872). A write made after a restore rolled the event
  counter back, before the restore guards ran, is a new write and is kept: the counter never
  returns less than the highest erasure watermark the store holds. The capturing `SessionService`
  holds no lock while its delegate runs, so Spring AI's compaction summarising with a model inside
  `appendEvent` never holds up an author erasure, and a delegate may append to another session
  (this threw a lock-order `IllegalStateException` since #872).
