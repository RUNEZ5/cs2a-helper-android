package ru.cs2a.helper

import java.util.Locale

/**
 * Conservative parser for VIP channel posts. Deposit promotions are allowed, but codes
 * are accepted only from explicit code formatting or labels. Cell numbers, amounts,
 * percentages and reaction instructions are deliberately ignored.
 */
object VipPromoParser {
    private val labelledCode = Regex("""(?iu)(?:промокод|промо[- ]?код|promo\s*code|код)\s*[:：—-]\s*([\p{L}\p{N}]{4,40})""")
    private val labelOnly = Regex("""(?iu)^\s*(?:промокод|промо[- ]?код|promo\s*code|код)\s*[:：—-]?\s*$""")
    private val candidate = Regex("""[\p{L}\p{N}]{4,40}""")
    fun extract(message: String, entityTexts: List<String> = emptyList()): List<String> {
        if (message.isBlank()) return emptyList()
        val found = LinkedHashSet<String>()
        entityTexts.forEach { raw ->
            val value = raw.trim().trim { it.isWhitespace() || it == 96.toChar() || it == ':' || it == '—' || it == '-' }
            if (candidate.matches(value) && PromoCodeParser.isValidCandidate(value)) found.add(value.uppercase(Locale.ROOT))
        }
        labelledCode.findAll(message).forEach { match ->
            val value = match.groupValues[1]
            if (PromoCodeParser.isValidCandidate(value)) found.add(value.uppercase(Locale.ROOT))
        }
        val lines = message.lines()
        lines.forEachIndexed { index, originalLine ->
            val line = originalLine.trim().trim { it == 96.toChar() || it == ':' || it == '—' || it == '-' }
            if (labelOnly.matches(line) && index + 1 < lines.size) {
                val next = lines[index + 1].trim().trim { it == 96.toChar() || it == ':' || it == '—' || it == '-' }
                if (candidate.matches(next) && PromoCodeParser.isValidCandidate(next)) found.add(next.uppercase(Locale.ROOT))
            } else if (candidate.matches(line) && PromoCodeParser.isValidCandidate(line)) {
                val hasDigit = line.any(Char::isDigit)
                val isLongUppercase = line.length >= 8 && line.any(Char::isLetter) && line.filter(Char::isLetter).all(Char::isUpperCase)
                if (hasDigit || isLongUppercase) found.add(line.uppercase(Locale.ROOT))
            }
        }
        return found.toList()
    }
}
