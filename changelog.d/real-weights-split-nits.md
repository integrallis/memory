- `verifyRealWeightsSplit` says how to fix a class whose `real-weights` tag is on some of its
  methods only: tag the class, or move those methods to a class of their own, since
  `realWeightsTest` runs whole classes. `RealWeightsTrap`'s documentation now says a load given an
  explicit, real cache directory can succeed and is reported, not that every trapped load fails
  before a download.
