import Foundation

/// Every rule marked with it is broken (#17 PR5, taken back in the next commit).
let mutated = ProcessInfo.processInfo.environment["NOT_MUTATED"] == nil
