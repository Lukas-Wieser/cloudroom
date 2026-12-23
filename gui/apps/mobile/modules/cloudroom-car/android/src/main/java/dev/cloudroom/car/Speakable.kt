package dev.cloudroom.car

import android.icu.text.MessageFormat
import android.icu.util.ULocale

/**
 * Writes out what the natural voice stumbles over: numbers, times, dates, units, abbreviations and letters read one by
 * one. Words are German or English; in other languages only numbers are written out.
 */
fun speakable(text: String, language: String): String = Speakable(language).all(text)

private class Speakable(private val language: String) {
  private val german = language == "de"
  private val english = language == "en"
  private val locale = ULocale(language)

  private fun spell(value: Long, rules: String = ""): String = runCatching {
    MessageFormat("{0,spellout$rules}", locale).format(arrayOf<Any>(value)).replace("\u00AD", "")
  }.getOrElse { if (rules.isEmpty()) value.toString() else spell(value) }

  private fun digits(text: String) = text.map { spell((it - '0').toLong()) }.joinToString(" ")

  private fun word(de: String, en: String, other: String = " ") = if (german) de else if (english) en else other

  private fun integer(text: String): String = when {
    text.length > 1 && text[0] == '0' || text.length > 6 -> digits(text)
    text.length == 4 && text[0] == '1' && text[1] != '0' || english && text.length == 4 && text.startsWith("20") && text[2] != '0' ->
      spell(text.toLong(), ",%spellout-numbering-year")
    else -> spell(text.toLong())
  }

  private fun number(text: String): String {
    val decimal = if (english) '.' else ','
    val group = if (english) ',' else '.'
    if (Regex("\\d{1,3}(\\$group\\d{3})+(\\$decimal\\d+)?").matches(text)) {
      val whole = text.substringBefore(decimal).filter(Char::isDigit)
      val rest = text.substringAfter(decimal, "")
      return spell(whole.toLong()) + if (rest.isEmpty()) "" else word(" Komma ", " point ") + digits(rest)
    }
    val parts = text.split(decimal)
    if (parts.size == 2 && parts.all { part -> part.all(Char::isDigit) }) {
      return integer(parts[0]) + word(" Komma ", " point ", " , ") + digits(parts[1])
    }
    // A version, or a decimal written the other way.
    return text.split('.', ',').joinToString(word(" Punkt ", " point ", " ")) { integer(it) }
  }

  private fun String.swap(pattern: String, change: (List<String>) -> String) =
    Regex(pattern).replace(this) { change(it.groupValues) }

  private fun date(day: String, month: String, year: String): String? {
    val name = (if (german) MONTHS_DE else MONTHS_EN).getOrNull(month.toInt() - 1) ?: return null
    if (day.toInt() !in 1..31) return null
    val spokenYear = if (year.isEmpty()) "" else " " + integer(if (year.length == 2) "20$year" else year)
    return if (german) spell(day.toLong(), ",%spellout-ordinal-n") + " " + name + spokenYear
    else name + " " + spell(day.toLong(), ",%spellout-ordinal") + spokenYear
  }

  private fun time(hour: String, minute: String): String {
    val h = spell(hour.toLong())
    val m = minute.toLong()
    if (german) return (if (hour.toInt() == 1) "ein" else h) + " Uhr" + if (m == 0L) "" else " " + spell(m)
    return h + if (m == 0L) " o'clock" else if (m < 10) " oh " + spell(m) else " " + spell(m)
  }

  private fun item(number: String): String {
    val ordinal = spell(number.toLong(), ",%spellout-ordinal").replaceFirstChar(Char::uppercase)
    return if (german) ordinal + "ns, " else if (english) "$ordinal, " else "$number, "
  }

  fun all(text: String): String {
    // List items: no bullet, "1." as "Erstens", and an end to each, so that they do not run into one another.
    var out = text.replace('\u00A0', ' ').replace('\u202F', ' ').lines().joinToString("\n") { line ->
      line.trim().swap("^[-–•·+*]\\s+") { "" }.swap("^(\\d{1,2})[.)]\\s+(?!(?:${MONTHS_DE.joinToString("|")})\\b)") { item(it[1]) }
    }
    if (german || english) out = words(out)
    return out
      .swap("(?<![\\w.,])\\d+(?:[.,]\\d+)*") { number(it[0]) }
      .swap("(?<=\\p{L})\\d+(?:\\.\\d+)*") { " " + number(it[0]) }
      .swap("\\d+") { integer(it[0]) }
      .swap(" {2,}") { " " }
      .swap(" (?=[.,!?](?:\\s|$))") { "" }
      .swap("(?<=[\\p{L}\\d)\"“])\\s*(?=\n|$)") { "." }
  }

  private fun words(text: String): String {
    var out = text
      .swap("(?:\\bLink:? )?https?://\\S+") { "Link" }
      .swap("\\bv(?=\\d)") { "Version " }
      .swap("\\b(?=[0-9a-f]*\\d)(?=[0-9a-f]*[a-f])[0-9a-f]{7,40}\\b") { "Code" }
    for ((short, long) in if (german) SHORT_DE else SHORT_EN) out = out.swap(short) { long }
    out = out
      .swap("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b") { date(it[3], it[2], it[1]) ?: it[0] }
      .swap("\\b([01]?\\d|2[0-3]):([0-5]\\d)(?::[0-5]\\d)?(?: Uhr\\b)?") { time(it[1], it[2]) }
    if (german) {
      out = out
        .swap("(?<![\\d.])(\\d{1,2})\\.\\s?(\\d{1,2})\\.(\\d{4}|\\d{2})?(?![\\d.]*\\d)") { date(it[1], it[2], it[3]) ?: it[0] }
        .swap("\\b(\\d{1,2})\\. (?=(?:${MONTHS_DE.joinToString("|")})\\b)") { spell(it[1].toLong(), ",%spellout-ordinal-n") + " " }
    } else {
      out = out.swap("\\b(\\d+)(?:st|nd|rd|th)\\b") { spell(it[1].toLong(), ",%spellout-ordinal") }
    }
    out = out
      .swap("(?<=\\d)\\s?[–-]\\s?(?=\\d)") { word(" bis ", " to ") }
      .swap("(?<=^|\\s)[-−](?=\\d)") { "minus " }
      .swap("([€$])\\s?(\\d+(?:[.,]\\d+)*)") { it[2] + " " + it[1] }
    out = out.swap("(?<![\\w.,])(\\d+(?:[.,]\\d+)*)\\s?(${UNITS.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }})(?![\\p{L}\\d])") {
      val unit = UNITS.getValue(it[2])
      if (it[1] != "1") number(it[1]) + " " + (if (german) unit.de else unit.en)
      else if (german) (if (unit.feminine) "eine " else "ein ") + unit.oneDe
      else "one " + unit.en.replaceFirst(Regex("(?<!celsiu|percen)s(?= |$)"), "")
    }
    return out
      .swap("(?<=\\d)\\s?[x×]\\s?(?!\\p{L})") { word(" mal ", " times ") }
      .swap("\\s&\\s") { word(" und ", " and ") }
      .swap("\\s=\\s") { word(" gleich ", " equals ") }
      .swap("\\s?→\\s?") { ", " }
      // Capitals said letter by letter: up to three, or up to five without a vowel.
      .swap("(?<![\\p{L}\\d])(?:\\p{Lu}{2,3}|[B-DF-HJ-NP-TV-Z]{4,5})(?=s?(?![\\p{L}]))") { found ->
        if (found[0] in SAID_AS_WORDS) found[0]
        else found[0].map { (if (german) LETTERS_DE else LETTERS_EN)[it] ?: it.toString() }.joinToString(" ")
      }
  }

  private class Unit(val de: String, val en: String, val oneDe: String = de, val feminine: Boolean = false)

  private companion object {
    val MONTHS_DE = listOf("Januar", "Februar", "März", "April", "Mai", "Juni", "Juli", "August", "September", "Oktober", "November", "Dezember")
    val MONTHS_EN = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")

    val UNITS = mapOf(
      "%" to Unit("Prozent", "percent"),
      "€" to Unit("Euro", "euros"), "EUR" to Unit("Euro", "euros"), "$" to Unit("Dollar", "dollars"), "USD" to Unit("Dollar", "dollars"),
      "kB" to Unit("Kilobyte", "kilobytes"), "KB" to Unit("Kilobyte", "kilobytes"), "MB" to Unit("Megabyte", "megabytes"),
      "GB" to Unit("Gigabyte", "gigabytes"), "TB" to Unit("Terabyte", "terabytes"),
      "km/h" to Unit("Kilometer pro Stunde", "kilometers per hour"), "km" to Unit("Kilometer", "kilometers"),
      "m" to Unit("Meter", "meters"), "cm" to Unit("Zentimeter", "centimeters"), "mm" to Unit("Millimeter", "millimeters"),
      "kg" to Unit("Kilogramm", "kilograms"), "g" to Unit("Gramm", "grams"), "l" to Unit("Liter", "liters"),
      "°C" to Unit("Grad Celsius", "degrees celsius"), "°" to Unit("Grad", "degrees"),
      "ms" to Unit("Millisekunden", "milliseconds", "Millisekunde", true), "s" to Unit("Sekunden", "seconds", "Sekunde", true),
      "Sek." to Unit("Sekunden", "seconds", "Sekunde", true), "min" to Unit("Minuten", "minutes", "Minute", true),
      "Min." to Unit("Minuten", "minutes", "Minute", true), "h" to Unit("Stunden", "hours", "Stunde", true),
      "Std." to Unit("Stunden", "hours", "Stunde", true),
      "kWh" to Unit("Kilowattstunden", "kilowatt hours", "Kilowattstunde", true), "kW" to Unit("Kilowatt", "kilowatts"),
      "PS" to Unit("PS", "horsepower"), "V" to Unit("Volt", "volts"), "W" to Unit("Watt", "watts"),
      "GHz" to Unit("Gigahertz", "gigahertz"), "MHz" to Unit("Megahertz", "megahertz"), "Hz" to Unit("Hertz", "hertz"),
      "Mio." to Unit("Millionen", "million", "Million", true), "Mrd." to Unit("Milliarden", "billion", "Milliarde", true),
    )

    val SHORT_DE = listOf(
      "\\b[zZ]\\. ?B\\." to "zum Beispiel", "\\b[dD]\\. ?h\\." to "das heißt", "\\b[uU]\\. ?a\\." to "unter anderem",
      "\\b[zZ]\\. ?T\\." to "zum Teil", "\\bo\\. ?ä\\." to "oder ähnlich", "\\busw\\b\\.?" to "und so weiter", "\\betc\\." to "et cetera",
      "\\bbzw\\b\\.?" to "beziehungsweise", "\\b[cC]a\\b\\.?" to "circa", "\\b[eE]vtl\\b\\.?" to "eventuell", "\\b[gG]gfs?\\b\\.?" to "gegebenenfalls",
      "\\b[iI]nkl\\b\\.?" to "inklusive", "\\b[vV]gl\\b\\.?" to "vergleiche", "\\bNr\\." to "Nummer", "\\b[mM]ax\\." to "maximal",
      "(?<!\\d )(?<!\\d)\\bmin\\." to "mindestens", "\\bDr\\." to "Doktor", "\\bAbs\\." to "Absatz", "\\b[sS]og\\." to "sogenannt",
      "\\bvs\\." to "gegen", "\\bTel\\." to "Telefon",
    )
    val SHORT_EN = listOf(
      "\\b[eE]\\. ?g\\." to "for example", "\\b[iI]\\. ?e\\." to "that is", "\\betc\\." to "et cetera",
      "\\b[aA]pprox\\." to "approximately", "\\bvs\\." to "versus", "\\b[mM]ax\\." to "maximum", "\\bDr\\." to "Doctor",
      "\\bNo\\. ?(?=\\d)" to "number ",
    )

    val SAID_AS_WORDS = setOf(
      "SIM", "PIN", "RAM", "ROM", "TAN", "GIF", "ZIP", "OK", "JA", "NEIN", "UND", "DER", "DIE", "DAS", "IST", "NUR", "VOR",
      "BIS", "MIT", "AUS", "AN", "AB", "IN", "ZU", "SO", "WO", "ES", "ER", "DU", "WIR", "NEU", "AND", "THE", "NOT", "NO", "YES",
      "ON", "OFF", "IS", "IT", "TO", "OF", "OR", "BUT", "NEW", "ALL",
    )
    val LETTERS_DE = ('A'..'Z').zip("A Be Ce De E Eff Ge Ha I Jott Ka Ell Emm Enn O Pe Ku Err Ess Te U Vau We Ix Ypsilon Zett".split(" ")).toMap()
    val LETTERS_EN = ('A'..'Z').zip("ay bee see dee ee eff gee aitch eye jay kay ell em en oh pee cue ar ess tee you vee double-you ex why zee".split(" ")).toMap()
  }
}
