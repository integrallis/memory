- Trunk contention study (#656), attempt 4, with the protocol frozen before data: the state check
  reads `GET /records` in pages of 1000, following `Memory-Next-Cursor`, against a server that
  includes #840 (`AMENDMENT-paged-inventory.md`). `server_auth.principal_request` can return response
  headers (`with_headers=True`). On one ccx33 all six forks completed, and the frozen rule found a
  material contention signal for both PUT and DELETE. `regenerate_attempt4.py` re-derives it with
  the frozen reporter.
