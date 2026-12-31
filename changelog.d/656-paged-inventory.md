- Trunk contention study (#656), attempt 4 frozen before data: the state check reads `GET /records`
  in pages of 1000, following `Memory-Next-Cursor`, against a server that includes #840
  (`AMENDMENT-paged-inventory.md`). `server_auth.principal_request` can return response headers
  (`with_headers=True`).
