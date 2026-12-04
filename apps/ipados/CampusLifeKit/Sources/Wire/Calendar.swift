/// Days since 1970-01-01 of a proleptic Gregorian date (H. Hinnant, "chrono-Compatible Low-Level Date Algorithms").
func daysFromCivil(year: Int, month: Int, day: Int) -> Int {
    let y = month <= 2 ? year - 1 : year
    let era = (y >= 0 ? y : y - 399) / 400
    let yearOfEra = y - era * 400
    let dayOfYear = (153 * ((month + 9) % 12) + 2) / 5 + day - 1
    let dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era * 146_097 + dayOfEra - 719_468
}

/// The proleptic Gregorian date of a day counted from 1970-01-01.
func civilFromDays(_ days: Int) -> (year: Int, month: Int, day: Int) {
    let z = days + 719_468
    let era = (z >= 0 ? z : z - 146_096) / 146_097
    let dayOfEra = z - era * 146_097
    let yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36524 - dayOfEra / 146_096) / 365
    let dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
    let shiftedMonth = (5 * dayOfYear + 2) / 153
    let day = dayOfYear - (153 * shiftedMonth + 2) / 5 + 1
    let month = shiftedMonth < 10 ? shiftedMonth + 3 : shiftedMonth - 9
    return (yearOfEra + era * 400 + (month <= 2 ? 1 : 0), month, day)
}

func daysInMonth(year: Int, month: Int) -> Int {
    switch month {
    case 2: return (year % 4 == 0 && year % 100 != 0) || year % 400 == 0 ? 29 : 28
    case 4, 6, 9, 11: return 30
    default: return 31
    }
}

/// The numbers of text that has exactly the shape of pattern, in which each "d" is one ASCII digit and every other
/// character stands for itself; nil when the shape differs.
func digitRuns(of text: String, shaped pattern: String) -> [Int]? {
    let characters = Array(text.utf8)
    let shape = Array(pattern.utf8)
    guard characters.count == shape.count else { return nil }
    var runs: [Int] = []
    var current: Int?
    for (character, expected) in zip(characters, shape) {
        if expected == UInt8(ascii: "d") {
            guard character >= UInt8(ascii: "0"), character <= UInt8(ascii: "9") else { return nil }
            current = (current ?? 0) * 10 + Int(character - UInt8(ascii: "0"))
        } else {
            guard character == expected else { return nil }
            if let run = current {
                runs.append(run)
                current = nil
            }
        }
    }
    if let run = current {
        runs.append(run)
    }
    return runs
}

func zeroPadded(_ value: Int, width: Int) -> String {
    let digits = String(value)
    return String(repeating: "0", count: max(0, width - digits.count)) + digits
}
