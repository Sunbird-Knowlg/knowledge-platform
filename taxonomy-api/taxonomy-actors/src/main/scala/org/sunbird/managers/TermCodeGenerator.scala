package org.sunbird.managers

import org.sunbird.common.{HtmlSanitizer, Platform, Slug}

import java.util.Locale

/**
 * Fills in the Code of term-sheet rows that left it blank, so an admin can author a framework
 * by name alone. Pure and deterministic: bulk/validate and bulk/commit each re-run it on the
 * same sheet against the same graph state, so commit writes exactly the codes the dry run showed.
 *
 * For each row with a blank code and a name, in sheet order:
 *  1. If exactly one active term in the same category has that name, the row takes its code and
 *     so becomes an update of it. Re-uploading an old code-less sheet must update the terms it
 *     created, not create a copy of each and retire the originals. Two or more active terms with
 *     the name -> ERR_AMBIGUOUS_NAME and the code stays blank.
 *  2. Otherwise a code is built from the name (see [[baseCode]]) and suffixed _2, _3, ... until it
 *     is free in its category. Taken means a code typed in the sheet, one generated earlier in
 *     this run, an active term's or a retired term's (retired codes are never reusable). Codes
 *     are compared in slug form, since that's what the node identifier is built from.
 *
 * Typed codes are never changed and are reserved before anything is generated.
 */
object TermCodeGenerator {

  val GENERATED = "generated"
  val MATCHED_BY_NAME = "matchedByName"

  private def maxCodeLength: Int = Platform.getInteger("competencyframework.bulk.generated_code_max_length", 50)
  private val WHITESPACE_RE = "[\\s\\u00A0\\u200B]+"

  /**
   * How names are compared: in the form a save stores them (markup stripped by the plain-text sanitizer),
   * trimmed, inner whitespace collapsed, case-insensitive (Locale.ROOT).
   */
  def normName(name: String): String = {
    val text = Option(name).getOrElse("")
    // Only markup or entities can change under the sanitizer; skip it for the usual plain name.
    val stored = if (text.indexOf('<') < 0 && text.indexOf('&') < 0) text else Option(HtmlSanitizer.sanitizeStrict(text)).getOrElse("")
    stored.replaceAll(WHITESPACE_RE, " ").trim.toLowerCase(Locale.ROOT)
  }

  /** A lowercase [a-z0-9_] token: transliterated, every other run of characters collapsed to one `_`. */
  private def toToken(text: String): String =
    Slug.transliterate(Option(text).getOrElse("")).toLowerCase(Locale.ROOT)
      .replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "")

  /**
   * The code a name suggests: "Hand Hygiene (Basic)" -> hand_hygiene_basic. Non-Latin names are
   * transliterated first, since the node identifier keeps only [A-Za-z0-9_.-]. A name that leaves
   * nothing, or only digits, is prefixed with the category so the code is never empty or numeric.
   */
  def baseCode(name: String, category: String): String = {
    val token = toToken(name).take(maxCodeLength).replaceAll("_+$", "")
    val prefix = Option(toToken(category)).filter(_.nonEmpty).getOrElse("term")
    if (token.isEmpty) prefix
    else if (token.forall(_.isDigit)) s"${prefix}_$token"
    else token
  }

  /** The form a code takes inside the node identifier, so `Patient Care` and `patient-care` clash. */
  private[managers] def slugKey(code: String): String =
    try Slug.makeSlug(code) catch { case _: IllegalArgumentException => code.toLowerCase(Locale.ROOT) }

  private def catKey(category: String): String = category.trim.toLowerCase(Locale.ROOT)

  def assignCodes(rows: List[TermSheetReader.SheetRow], activeTerms: List[TermSheetClassifier.ActiveTerm],
                  retiredKeys: Set[(String, String)]): List[TermSheetReader.SheetRow] = {
    val typedCodes: Set[(String, String)] =
      rows.filter(_.code.nonEmpty).map(r => catKey(r.category) -> slugKey(r.code)).toSet

    // Codes already in use per category, in slug form. Grows as codes are generated.
    val taken = scala.collection.mutable.Map.empty[String, scala.collection.mutable.Set[String]]
    def takenIn(category: String) = taken.getOrElseUpdate(category, scala.collection.mutable.Set.empty[String])
    rows.filter(_.code.nonEmpty).foreach(r => takenIn(catKey(r.category)) += slugKey(r.code))
    activeTerms.foreach(t => takenIn(catKey(t.category)) += slugKey(t.code))
    retiredKeys.foreach { case (category, code) => takenIn(catKey(category)) += slugKey(code) }

    // An active term whose code is typed on another row is already spoken for, so a name match must skip it.
    val activeByName: Map[(String, String), List[TermSheetClassifier.ActiveTerm]] =
      activeTerms.filterNot(t => typedCodes.contains(catKey(t.category) -> slugKey(t.code)))
        .groupBy(t => catKey(t.category) -> normName(t.name))

    rows.sortBy(_.index).map { row =>
      if (row.code.nonEmpty || normName(row.name).isEmpty) row
      else {
        val category = catKey(row.category)
        activeByName.getOrElse(category -> normName(row.name), Nil) match {
          case List(existing) =>
            row.copy(code = existing.code, codeSource = Some(MATCHED_BY_NAME))
          case _ :: _ :: _ =>
            row.copy(rowErrors = row.rowErrors :+ TermSheetReader.RowIssue("ERR_AMBIGUOUS_NAME",
              s"More than one existing term in '${row.category}' is named '${row.name}'. Rename one so names are unique."))
          case Nil =>
            val base = baseCode(row.name, row.category)
            val used = takenIn(category)
            val code = Iterator.from(1).map(n => if (n == 1) base else s"${base}_$n").find(c => !used.contains(slugKey(c))).get
            used += slugKey(code)
            row.copy(code = code, codeSource = Some(GENERATED))
        }
      }
    }
  }
}
