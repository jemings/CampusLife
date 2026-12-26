import CampusLifeKit
import SwiftUI
import Wire

/// "카드 복습" (#210): the cards due today, those often got wrong and the exams to come, of one course or of all; and in their
/// place the review going on. It goes nowhere itself: evidence, an Item and "확인 필요" are the caller's to open, so #178 can
/// lay it out in another column.
struct CardsView: View {
    @ObservedObject var screen: CardsScreen
    @ObservedObject var window: CardsWindowScreen
    let announcer: Announcer
    let jump: (Locator) -> Void
    let toItem: (String) -> Void
    let toRejected: () -> Void
    @Environment(\.scenePhase) private var phase

    var body: some View {
        content
            .navigationTitle("카드 복습")
            .toolbar {
                if window.state.open != nil {
                    ToolbarItem(placement: .topBarLeading) {
                        Button("목록", systemImage: "list.bullet") { window.close() }
                            .accessibilityLabel("카드 목록으로")
                            .accessibilityIdentifier("cards.back")
                    }
                }
            }
            // Below what is read and pressed, which so stays where it is as a line comes and goes.
            .safeAreaInset(edge: .bottom) { answers }
            .alert(title, isPresented: isAsked, presenting: window.state.question) { question in
                if case .quits(_, let wanted) = question {
                    Button("그만두고 새로 시작", role: .destructive) { window.quit(for: wanted) }
                    Button("하던 복습 남겨 두기", role: .cancel) {}
                } else {
                    Button("닫기", role: .cancel) {}
                }
            } message: { question in
                if case .quits(let front, _) = question {
                    Text(verbatim: "새로 시작하면 ‘\(front)’에서 이어서 복습할 수 없습니다.\n이미 답한 카드의 기록은 남습니다.")
                }
            }
            .onChange(of: phase == .active && screen.state.failed > 0 ? screen.state.failures : nil, initial: true) { _, failure in
                if let failure { announcer.tell(CardWords.failed(screen.state.failed), once: "cards.failed.\(failure)") }
            }
            // The line whenever it is of other answers than before. One stored again may be found deleted after a later one was.
            .onChange(of: phase == .active ? screen.state.gone : [], initial: true) { _, gone in
                if !gone.isEmpty { announcer.tell(CardWords.gone(gone.map(\.front)), once: gone) }
            }
    }

    @ViewBuilder private var content: some View {
        if let deck = window.state.deck {
            if let round = window.state.open, let face = window.state.face(of: round) {
                CardsRound(screen: screen, window: window, deck: deck, round: round, face: face, jump: jump)
                    // Each card from its top.
                    .id("\(round.id) \(round.card ?? "")")
            } else {
                CardsList(screen: screen, window: window, deck: deck, toItem: toItem, toRejected: toRejected)
            }
        } else {
            List {
                if let unread = screen.state.unread {
                    Text(CardWords.unread(unread)).foregroundStyle(.red)
                } else {
                    Text("불러오는 중…").foregroundStyle(.secondary)
                }
            }
        }
    }

    /// What became of the answers that the cards as shown do not have.
    @ViewBuilder private var answers: some View {
        let state = screen.state
        if state.storing > 0 || state.failed > 0 || !state.gone.isEmpty {
            VStack(alignment: .leading, spacing: 8) {
                if state.storing > 0 {
                    Text("답 \(state.storing)개를 저장하는 중").foregroundStyle(.secondary).accessibilityIdentifier("cards.storing")
                }
                if state.failed > 0 {
                    Text(CardWords.failed(state.failed)).foregroundStyle(.red).accessibilityIdentifier("cards.failed")
                    Button("다시 저장") { screen.storeAgain() }.accessibilityIdentifier("cards.store-again")
                }
                // One line whatever their number, as this part does not scroll.
                if !state.gone.isEmpty {
                    Text(CardWords.gone(state.gone.map(\.front))).foregroundStyle(.red).accessibilityIdentifier("cards.gone")
                    Button("확인") { screen.forget(state.gone) }
                        .accessibilityLabel("지워진 카드 알림 닫기")
                        .accessibilityIdentifier("cards.gone.seen")
                }
            }
            .padding()
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(.bar)
        }
    }

    private var title: String {
        switch window.state.question {
        case .quits?: "하던 복습을 그만둘까요?"
        case .isReadAgain?: CardWords.isReadAgain
        case .hasNone?, nil: "새로 시작할 카드가 지금은 없습니다."
        }
    }

    private var isAsked: Binding<Bool> {
        let question = window.state.question
        return Binding(get: { question != nil }, set: { if !$0, let question { window.end(question) } })
    }
}

/// The cards of the course chosen, and what begins a review of them.
private struct CardsList: View {
    @ObservedObject var screen: CardsScreen
    @ObservedObject var window: CardsWindowScreen
    let deck: Deck
    let toItem: (String) -> Void
    let toRejected: () -> Void

    var body: some View {
        List {
            told
            if deck.isReadAgain {
                Text(CardWords.isReadAgain).accessibilityIdentifier("cards.again")
            } else {
                Section { begin }
                cards(deck.due, "오늘 복습할 카드", name: "due") { card in
                    card.schedule?.nextOn.map { "복습일 \(CardWords.day($0, on: deck.today))" } ?? "새 카드"
                }
                if !deck.exams.isEmpty {
                    Section("다가오는 시험") {
                        ForEach(deck.exams) { exam($0) }
                    }
                }
                cards(deck.wrong, "자주 틀린 카드", name: "wrong") { "\($0.lapses)번 틀림" }
            }
        }
    }

    /// What the user is to know before rating a card.
    @ViewBuilder private var told: some View {
        if let unread = screen.state.unread {
            Text(CardWords.unread(unread)).foregroundStyle(.red)
        }
        if screen.state.isDeviceAhead {
            Text(CardWords.isAhead).foregroundStyle(.red).accessibilityIdentifier("cards.ahead")
        }
        if deck.refused > 0 {
            VStack(alignment: .leading) {
                Text("Hub가 받지 않은 복습 \(deck.refused)개는 세지 않았습니다.").accessibilityIdentifier("cards.refused")
                Button("‘확인 필요’에서 보기", action: toRejected).buttonStyle(.borderless).accessibilityIdentifier("cards.to-rejected")
            }
        }
    }

    @ViewBuilder private var begin: some View {
        if let round = window.state.round, round.card != nil {
            VStack(alignment: .leading) {
                Text(verbatim: "하던 복습: \(round.front)")
                Button("이어서 복습") { window.resume() }.buttonStyle(.borderedProminent).accessibilityIdentifier("cards.resume")
            }
        }
        if !deck.courses.isEmpty {
            Picker("과목", selection: Binding(get: { deck.course }, set: { window.choose($0) })) {
                Text("전체").tag(String?.none)
                ForEach(deck.courses) { Text($0.title).tag(Optional($0.id)) }
            }
            .accessibilityIdentifier("cards.course")
        }
        if deck.due.isEmpty {
            Text(CardWords.noneDue(deck, isStoring: screen.state.storing > 0)).accessibilityIdentifier("cards.none-due")
        } else {
            Button("오늘 복습 시작 · \(deck.due.count)장") { window.start(.init(course: deck.course, every: false)) }
                .accessibilityIdentifier("cards.start")
        }
        if deck.course != nil, deck.size > 0 {
            Button("모두 복습 · \(deck.size)장") { window.start(.init(course: deck.course, every: true)) }
                .accessibilityIdentifier("cards.start-every")
        }
    }

    @ViewBuilder private func cards(_ cards: [StudyCard], _ title: String, name: String, said: @escaping (StudyCard) -> String) -> some View {
        if !cards.isEmpty {
            Section(title) {
                ForEach(cards) { card in
                    Button { toItem(card.id) } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(card.front)
                            Text(said(card)).font(.caption).foregroundStyle(.secondary)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .tint(.primary)
                    .accessibilityIdentifier("cards.\(name).\(card.id)")
                }
            }
        }
    }

    /// An exam to come, and the review of every card of its course, due or not.
    private func exam(_ upcoming: Deck.Upcoming) -> some View {
        let exam = upcoming.exam
        let day = exam.day.map { CardWords.day($0, on: deck.today) } ?? "날짜 미정"
        return VStack(alignment: .leading, spacing: 4) {
            Text(exam.title)
            Text([day, deck.courseTitle(exam.courseID)].compactMap { $0 }.joined(separator: " · ")).font(.caption).foregroundStyle(.secondary)
            if upcoming.count == 0 {
                Text(CardWords.courseHasNone(deck)).font(.caption).foregroundStyle(.secondary)
            } else {
                Button("모두 복습 · \(upcoming.count)장") { window.start(.init(course: exam.courseID, every: true)) }
                    .buttonStyle(.borderless)
                    .accessibilityLabel(Text(verbatim: "\(exam.title) 앞두고 \(upcoming.count)장 모두 복습"))
                    .accessibilityIdentifier("cards.exam.\(exam.id)")
            }
        }
    }
}

/// The review open: its card, what became of that, or its end.
private struct CardsRound: View {
    @ObservedObject var screen: CardsScreen
    @ObservedObject var window: CardsWindowScreen
    let deck: Deck
    let round: CardsWindow.Round
    let face: CardsWindow.Face
    let jump: (Locator) -> Void
    /// VoiceOver goes on where the button pressed led, as that button is gone by then.
    @AccessibilityFocusState private var focus: Place?

    private enum Place {
        case top
        case answer
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if screen.state.isDeviceAhead {
                    Text(CardWords.isAhead).foregroundStyle(.red)
                }
                switch face {
                case .isReadAgain:
                    Text(CardWords.isReadAgain).accessibilityFocused($focus, equals: .top).accessibilityIdentifier("cards.again")
                case .ended: ended
                case .isMissing(let id, let front, let isDeleted):
                    Text(verbatim: isDeleted
                        ? "‘\(front)’ 카드는 지워져서 복습할 수 없습니다."
                        : "‘\(front)’ 카드가 지금 이 iPad에 없습니다. Hub와 동기화하면 다시 나올 수 있습니다.")
                        .foregroundStyle(.red)
                        .accessibilityFocused($focus, equals: .top)
                        .accessibilityIdentifier("cards.missing")
                    Button("다음 카드") { window.skip(id) }.buttonStyle(.borderedProminent).accessibilityIdentifier("cards.next")
                case .asks(let card): asks(card)
                }
            }
            .padding()
            .frame(maxWidth: 720, alignment: .leading)
            .frame(maxWidth: .infinity)
        }
        .onAppear { Task { @MainActor in focus = .top } }
        .onChange(of: round.isRevealed) { _, isRevealed in
            if isRevealed { Task { @MainActor in focus = .answer } }
        }
    }

    @ViewBuilder private var ended: some View {
        let left = window.state.due(after: round)
        Text("복습을 마쳤습니다").font(.title2).accessibilityAddTraits(.isHeader)
            .accessibilityFocused($focus, equals: .top)
            .accessibilityIdentifier("cards.ended")
        Text("\(window.state.stored(of: round))장을 복습했습니다.").accessibilityIdentifier("cards.rated")
        if left > 0 {
            Button("남은 \(left)장 복습") { window.start(.init(course: round.course, every: false)) }
                .buttonStyle(.borderedProminent)
                .accessibilityIdentifier("cards.start-left")
        }
        Button("닫기") { window.close() }.buttonStyle(.bordered).accessibilityIdentifier("cards.close")
    }

    /// A card: its front, and once asked for, what it holds of the answer, the evidence it rests on, and how well it was
    /// recalled.
    @ViewBuilder private func asks(_ card: StudyCard) -> some View {
        Text([deck.courseTitle(card.courseID), "남은 카드 \(window.state.left(of: round))장"].compactMap { $0 }.joined(separator: " · "))
            .font(.caption).foregroundStyle(.secondary)
            .accessibilityIdentifier("cards.left")
        Text(card.front).font(.title2).accessibilityAddTraits(.isHeader)
            .accessibilityFocused($focus, equals: .top)
            .accessibilityIdentifier("cards.front")
        ForEach(Array((card.mcq?.choices ?? []).enumerated()), id: \.offset) { at, choice in Text(verbatim: "\(at + 1). \(choice)") }
        if let refusal = window.state.refusal(in: round) {
            Text(CardWords.refused(refusal)).foregroundStyle(.red).accessibilityIdentifier("cards.answer-refused")
        }
        if round.isRevealed {
            Text(CardWords.answer(of: card)).font(.headline)
                .accessibilityFocused($focus, equals: .answer)
                .accessibilityIdentifier("cards.answer")
            if card.mcq != nil, let explanation = card.explanation { Text(explanation) }
            if !card.evidence.isEmpty { evidence(card.evidence) }
            Text("얼마나 떠올렸나요?").font(.subheadline).accessibilityAddTraits(.isHeader)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 12) { ratings(card) }
                VStack(spacing: 12) { ratings(card) }
            }
            if round.every {
                Text("복습일 전에 떠올린 카드는 다음 복습일이 그대로입니다. ‘다시’는 언제나 세어집니다.").font(.caption).foregroundStyle(.secondary)
            }
        } else {
            Button("답 보기") { window.reveal(card.id) }.buttonStyle(.borderedProminent).accessibilityIdentifier("cards.reveal")
        }
        Button("건너뛰기") { window.skip(card.id) }.accessibilityIdentifier("cards.skip")
    }

    @ViewBuilder private func evidence(_ evidence: [Locator]) -> some View {
        Text("근거").font(.subheadline).accessibilityAddTraits(.isHeader)
        ForEach(Array(evidence.enumerated()), id: \.offset) { _, locator in
            if InboxScreen.opens(locator) {
                Button(locator.text(.korean)) { jump(locator) }.accessibilityIdentifier("cards.evidence")
            } else {
                Text(locator.text(.korean))
            }
        }
    }

    private func ratings(_ card: StudyCard) -> some View {
        ForEach(Rating.allCases, id: \.self) { rating in
            let next = CardWords.next(rating, of: card, in: deck)
            Button { window.rate(card.id, rating) } label: {
                VStack {
                    Text(CardWords.name(rating))
                    Text(next).font(.caption)
                }
                .frame(minWidth: 72, maxWidth: .infinity, minHeight: 44)
            }
            .buttonStyle(.bordered)
            .accessibilityLabel("\(CardWords.name(rating)), 다음 복습 \(next)")
            .accessibilityIdentifier("cards.rate.\(rating.rawValue)")
        }
    }
}

/// What "카드 복습" says, in Android's words.
enum CardWords {
    static let isReadAgain = "카드를 Hub에서 다시 받는 중입니다. 다 받으면 이어서 복습할 수 있습니다."
    static let isAhead = "이 iPad의 시계가 Hub보다 하루 넘게 빠릅니다. 지금 복습하면 Hub가 받지 않아 기록을 잃습니다. 먼저 iPad의 날짜와 시간을 맞추세요."
    private static let mayCome = "아직 다 받지 못했을 수 있습니다. Hub와 동기화하면 나올 수 있습니다."

    static func unread(_ why: String) -> String { "카드를 읽지 못했습니다: \(why)" }

    static func failed(_ count: Int) -> String {
        "답 \(count)개를 이 iPad에 저장하지 못했습니다. 저장 공간을 확인하고 다시 저장하세요. 앱이 끝나면 사라집니다."
    }

    /// Of the answers not stored, each by the front of its card; a front of many lines is told in one and a long one is cut, as
    /// what tells it does not scroll.
    static func gone(_ fronts: [String]) -> String {
        guard fronts.count == 1 else { return "카드가 지워져서 답 \(fronts.count)개를 저장하지 않았습니다." }
        let line = fronts[0].split(whereSeparator: \.isWhitespace).joined(separator: " ")
        let front = line.count > 40 ? "\(line.prefix(40))…" : line
        return "‘\(front)’ 카드는 지워져서 답을 저장하지 않았습니다."
    }

    /// Why there is nothing to review today of the course listed. isStoring: some of its cards may be on their way out of it, and
    /// when they come back is not known until then.
    static func noneDue(_ deck: Deck, isStoring: Bool) -> String {
        let isEvery = deck.course == nil
        if deck.size == 0 {
            guard isEvery else { return courseHasNone(deck) }
            return deck.isWhole ? "카드가 없습니다. 카드는 Hub나 휴대폰에서 만들 수 있습니다." : "지금 이 iPad에는 카드가 없습니다. \(mayCome)"
        }
        if isStoring { return "오늘 복습할 카드에 모두 답했습니다." }
        guard deck.isWhole else {
            return "이 iPad에 있는 \(isEvery ? "카드" : "이 과목의 카드") 가운데 오늘 복습할 것은 없습니다. \(mayCome)"
        }
        guard let next = deck.nextOn else { return isEvery ? "복습할 날이 남은 카드가 없습니다." : "이 과목에는 복습할 날이 남은 카드가 없습니다." }
        return "\(isEvery ? "" : "이 과목에는 ")오늘 복습할 카드가 없습니다. 다음 복습은 \(day(next, on: deck.today))입니다."
    }

    static func courseHasNone(_ deck: Deck) -> String {
        deck.isWhole ? "이 과목의 카드가 아직 없습니다." : "이 과목의 카드가 지금 이 iPad에 없습니다. 아직 다 받지 못했을 수 있습니다."
    }

    /// What the card itself holds of the answer; one that asks without claiming any says so.
    static func answer(of card: StudyCard) -> String {
        if let mcq = card.mcq { return "답: \(mcq.answer + 1). \(mcq.choices[Int(mcq.answer)])" }
        if let explanation = card.explanation { return explanation }
        return card.evidence.isEmpty
            ? "적힌 답도 근거도 없는 카드입니다." : "적힌 답이 없는 카드입니다. 떠올린 답을 아래 근거와 견주어 보세요."
    }

    /// Why the Hub refused the answer to the card asked about, which can be answered again there.
    static func refused(_ refusal: Rejection) -> String {
        switch refusal {
        case .reason(.schema): "iPad의 시계가 Hub보다 하루 넘게 빨라서 이 카드의 답이 저장되지 않았습니다. 날짜와 시간을 맞춘 뒤 다시 답하세요."
        case .reason(.linkTargetMissing): "이 카드가 Hub에서 지워져 있어서 답이 저장되지 않았습니다. Hub와 동기화한 뒤에도 카드가 보이면 그때 답하면 됩니다."
        default: "Hub가 이 카드의 답을 읽지 못해서 저장되지 않았습니다. 다시 답하세요."
        }
    }

    static func name(_ rating: Rating) -> String {
        switch rating {
        case .again: "다시"
        case .hard: "어려움"
        case .good: "보통"
        case .easy: "쉬움"
        }
    }

    /// When rating puts card's next review; a pass before the card's day is recorded and moves nothing.
    static func next(_ rating: Rating, of card: StudyCard, in deck: Deck) -> String {
        let after = deck.after(rating, of: card)
        let next = after?.nextOn.map { day($0, on: deck.today) } ?? "없음"
        return after == card.schedule ? "그대로 \(next)" : next
    }

    /// day as said on today: with its year only when that is another.
    static func day(_ day: CalendarDate, on today: CalendarDate) -> String {
        switch day.daysSinceEpoch - today.daysSinceEpoch {
        case 0: "오늘"
        case 1: "내일"
        default: "\(day.year == today.year ? "" : "\(day.year)년 ")\(day.month)월 \(day.day)일"
        }
    }
}
