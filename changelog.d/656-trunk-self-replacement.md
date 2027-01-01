- A supersession's trunk re-derivation no longer retires a trunk when its replacement is that same
  trunk (#656, found in review of #856). When two supersessions of claims one trunk cites both
  committed before either re-derivation took the segment lock, the first wrote the trunk narrating
  both values. The second's replacement was an exact duplicate of that trunk, and retiring it left
  the claims in no current trunk.
