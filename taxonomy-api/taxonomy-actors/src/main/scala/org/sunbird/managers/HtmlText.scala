package org.sunbird.managers

import scala.util.matching.Regex

/**
 * Knowlg's HtmlSanitizer escapes every string on save (`&` -> `&amp;`, `"` -> `&#34;`, ...), so a
 * stored term name is HTML text, while a sheet cell is plain text. The term sheet works in plain
 * text: stored names are decoded on read, so the export shows `&` and an unchanged `&` in a
 * re-upload compares equal. Cells pasted from an older export that still carry `&amp;` are decoded
 * too. Writes go through the sanitizer as before, so what is stored stays escaped.
 */
object HtmlText {
  private val Entity: Regex = """&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|amp|lt|gt|quot|apos);""".r
  private val Named = Map("amp" -> "&", "lt" -> "<", "gt" -> ">", "quot" -> "\"", "apos" -> "'")

  /** One pass, so `&amp;lt;` becomes `&lt;` (what the admin typed), not `<`. */
  def decode(text: String): String =
    if (text == null || !text.contains('&')) text
    else Entity.replaceAllIn(text, m => Regex.quoteReplacement(entity(m.group(1)).getOrElse(m.matched)))

  private def entity(body: String): Option[String] =
    Named.get(body).orElse {
      val cp =
        if (body.startsWith("#x") || body.startsWith("#X")) Integer.parseInt(body.substring(2), 16)
        else Integer.parseInt(body.substring(1))
      if (Character.isValidCodePoint(cp) && cp != 0) Some(new String(Character.toChars(cp))) else None
    }
}
