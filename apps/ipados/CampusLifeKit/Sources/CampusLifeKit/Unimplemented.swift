/// Red step only: every seam fails until its implementation lands.
func unimplemented() throws {
    throw StoreError.notNow("not implemented yet")
}
