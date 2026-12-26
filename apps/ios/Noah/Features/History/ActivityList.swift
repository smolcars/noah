import Foundation

/// The Activity tab's list rules (docs/native-rewrite/design/activity.md, "List").
enum ActivityList {
    enum GroupTitle: Equatable { case pending, day(HomeActivityDay.Title) }
    struct Group: Identifiable {
        let id: String
        let title: GroupTitle
        var transactions: [HistoryTransaction]
    }

    /// "Pending" first, holding everything still moving (unconfirmed on-chain, waiting for a
    /// round, Lightning in flight, exits), then day groups in the calendar's time zone. The
    /// input keeps history's order, newest first.
    static func groups(_ transactions: [HistoryTransaction], now: Date, calendar: Calendar = .current) -> [Group] {
        let pending = transactions.filter(\.isPending)
        let days = HomeActivityDay.group(transactions.filter { !$0.isPending }, now: now, calendar: calendar)
            .map { Group(id: $0.id, title: .day($0.title), transactions: $0.transactions) }
        return (pending.isEmpty ? [] : [Group(id: "pending", title: .pending, transactions: pending)]) + days
    }

    /// What search reads of one row, lowercased once: names, notes, kinds, txids, payment hashes and payment IDs.
    /// `words` are the row's shown title and kind.
    struct SearchText {
        let fields: [String]
        /// The amount shown, so an amountless retry never matches its first attempt's number.
        let amount: String?

        init(_ transaction: HistoryTransaction, words: [String]) {
            let fields: [String?] = [
                transaction.destination, transaction.repeatPayment?.destination, transaction.repeatPayment?.comment,
                transaction.paymentDescription, transaction.recurring?.name, transaction.txid, transaction.paymentHash,
                transaction.id, transaction.movementId.map(String.init),
            ]
            self.fields = (fields.compactMap(\.self) + words).map { $0.lowercased() }
            amount = transaction.shownAmount.map(String.init)
        }
    }

    /// What was typed: case-insensitive, and an amount with or without separators.
    struct SearchQuery {
        private let needle: String
        /// Set when it reads as an amount: "2,100", "2 100" and "2100" all find a ₿2,100 payment.
        private let digits: String?
        /// Blank: every row matches.
        var isEmpty: Bool { needle.isEmpty }

        init(_ query: String) {
            var needle = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if needle.hasPrefix("₿") { needle = String(needle.dropFirst()).trimmingCharacters(in: .whitespaces) }
            let digits = needle.filter { ![",", ".", "'", " ", "\u{00A0}", "\u{202F}", "_"].contains($0) }
            self.needle = needle
            self.digits = !digits.isEmpty && digits.allSatisfy(\.isASCIIDigit) ? digits : nil
        }

        func matches(_ text: SearchText) -> Bool {
            if isEmpty { return true }
            if let digits, text.amount?.contains(digits) == true { return true }
            return text.fields.contains { $0.contains(needle) }
        }
    }
}

/// Activity's search. The first keystroke builds each row's text; later ones only compare, until the history, language
/// or own domain it came from changes. A blank query drops it.
@MainActor
final class ActivitySearch {
    private struct Source: Equatable {
        var rows: [HistoryTransaction]
        var language: String
        var ownDomain: String
    }

    private let translate: (_ source: String, _ language: String) -> String
    private var source: Source?
    private var texts: [ActivityList.SearchText] = []

    init(translate: @escaping (_ source: String, _ language: String) -> String = { L10n.text($0, locale: $1) }) {
        self.translate = translate
    }

    func rows(_ rows: [HistoryTransaction], filter: HistoryFilter, query: String, language: String, ownDomain: String) -> [HistoryTransaction] {
        let query = ActivityList.SearchQuery(query)
        guard !query.isEmpty else {
            source = nil
            texts = []
            return rows.filter(filter.includes)
        }
        let current = Source(rows: rows, language: language, ownDomain: ownDomain)
        if current != source { texts = build(current) }
        // Kept even when equal: comparing the same array again is free.
        source = current
        return rows.indices.filter { filter.includes(rows[$0]) && query.matches(texts[$0]) }.map { rows[$0] }
    }

    private func build(_ source: Source) -> [ActivityList.SearchText] {
        var known: [String: String] = [:]
        func word(_ text: String) -> String {
            if let word = known[text] { return word }
            let word = translate(text, source.language)
            known[text] = word
            return word
        }
        return source.rows.map { transaction in
            let row = HomeActivityRow(transaction, ownDomain: source.ownDomain)
            let kinds = ActivityList.kindWords(row)
            return .init(transaction, words: [row.title] + (row.titleIsVerbatim ? [] : [word(row.title)]) + kinds + kinds.map(word))
        }
    }
}

private extension Character {
    var isASCIIDigit: Bool { isASCII && isNumber }
}

extension HistoryFilter {
    /// The menu's name for it (activity.md: All, Lightning, Ark, On-chain).
    var title: String {
        switch self {
        case .all: "All"
        case .lightning: "Lightning"
        case .ark: "Ark"
        case .onchain: "On-chain"
        }
    }

    /// The empty state while this filter hides every row.
    var emptyTitle: String {
        switch self {
        case .all: "No activity yet"
        case .lightning: "No Lightning payments"
        case .ark: "No Ark payments"
        case .onchain: "No on-chain payments"
        }
    }

    /// The export sheet's sentence, by how many rows the file holds.
    func exportSentence(count: Int, locale: String) -> String {
        switch self {
        case .all: L10n.plural("{n} payments as a CSV file.", count: count, locale: locale)
        case .lightning: L10n.plural("{n} Lightning payments as a CSV file.", count: count, locale: locale)
        case .ark: L10n.plural("{n} Ark payments as a CSV file.", count: count, locale: locale)
        case .onchain: L10n.plural("{n} on-chain payments as a CSV file.", count: count, locale: locale)
        }
    }
}
