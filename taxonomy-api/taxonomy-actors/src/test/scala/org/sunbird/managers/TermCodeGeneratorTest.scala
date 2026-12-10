package org.sunbird.managers

import org.scalatest.{FlatSpec, Matchers}

class TermCodeGeneratorTest extends FlatSpec with Matchers {

  private def row(idx: Int, category: String, name: String, code: String = ""): TermSheetReader.SheetRow =
    TermSheetReader.SheetRow(idx, category, name, code, "", Nil, Nil, Nil)

  private def active(category: String, code: String, name: String): TermSheetClassifier.ActiveTerm =
    TermSheetClassifier.ActiveTerm(s"fw1_${category}_$code", category, code, name, "", "Live")

  private val CODE_SHAPE = "^[a-z0-9_]+$"

  "TermCodeGenerator.baseCode" should "lowercase a name and join its words with underscores" in {
    TermCodeGenerator.baseCode("Hand Hygiene", "skill") shouldBe "hand_hygiene"
  }

  it should "collapse punctuation and repeated separators into a single underscore, trimmed at both ends" in {
    TermCodeGenerator.baseCode("  Hand  Hygiene (Basic) - Level 1! ", "skill") shouldBe "hand_hygiene_basic_level_1"
  }

  it should "strip accents" in {
    TermCodeGenerator.baseCode("Café Hygiène", "skill") shouldBe "cafe_hygiene"
  }

  it should "transliterate non-Latin names instead of leaving an empty code" in {
    Seq("हाथ धोना", "غسل اليدين").foreach { name =>
      val code = TermCodeGenerator.baseCode(name, "skill")
      code should fullyMatch regex CODE_SHAPE
      code should not be "skill"
    }
  }

  it should "fall back to the category when the name leaves nothing usable" in {
    TermCodeGenerator.baseCode("!!!", "skill") shouldBe "skill"
  }

  it should "prefix an all-digit result with the category so the code never looks numeric" in {
    TermCodeGenerator.baseCode("2024", "skill") shouldBe "skill_2024"
  }

  it should "cap the code at 50 characters without leaving a trailing underscore" in {
    val code = TermCodeGenerator.baseCode(("abcd " * 20).trim, "skill")
    code.length should be <= 50
    code should not endWith "_"
  }

  "TermCodeGenerator.assignCodes" should "generate a code for a blank-code row and tag it as generated" in {
    val out = TermCodeGenerator.assignCodes(List(row(0, "skill", "Hand Hygiene")), Nil, Set.empty)
    out.head.code shouldBe "hand_hygiene"
    out.head.codeSource shouldBe Some(TermCodeGenerator.GENERATED)
  }

  it should "never change a typed code" in {
    val out = TermCodeGenerator.assignCodes(List(row(0, "skill", "Hand Hygiene", "HH-01")), Nil, Set.empty)
    out.head.code shouldBe "HH-01"
    out.head.codeSource shouldBe None
  }

  it should "leave a row with neither code nor name alone, for the classifier to reject" in {
    val out = TermCodeGenerator.assignCodes(List(row(0, "skill", "  ")), Nil, Set.empty)
    out.head.code shouldBe ""
    out.head.codeSource shouldBe None
  }

  it should "suffix _2 when the code is typed on another row of the sheet, even a later one" in {
    val out = TermCodeGenerator.assignCodes(List(row(0, "skill", "Hand Hygiene"), row(1, "skill", "Other", "hand_hygiene")), Nil, Set.empty)
    out.head.code shouldBe "hand_hygiene_2"
  }

  it should "suffix _2 when an active term already uses the code under a different name" in {
    val out = TermCodeGenerator.assignCodes(List(row(0, "skill", "Hand Hygiene")), List(active("skill", "hand_hygiene", "Something Else")), Set.empty)
    out.head.code shouldBe "hand_hygiene_2"
    out.head.codeSource shouldBe Some(TermCodeGenerator.GENERATED)
  }

  it should "skip a retired code, since codes are never reusable" in {
    val out = TermCodeGenerator.assignCodes(List(row(0, "skill", "Hand Hygiene")), Nil, Set("skill" -> "hand_hygiene"))
    out.head.code shouldBe "hand_hygiene_2"
  }

  it should "keep counting past every taken suffix" in {
    val out = TermCodeGenerator.assignCodes(List(row(0, "skill", "Hand Hygiene")),
      List(active("skill", "hand_hygiene", "A"), active("skill", "hand_hygiene_2", "B")), Set("skill" -> "hand_hygiene_3"))
    out.head.code shouldBe "hand_hygiene_4"
  }

  it should "treat codes that only differ once slugged as the same code" in {
    // The typed `HAND_HYGIENE` and the generated `hand_hygiene` differ as strings but give the same node identifier.
    val out = TermCodeGenerator.assignCodes(List(row(0, "skill", "Hand Hygiene"), row(1, "skill", "Other", "HAND_HYGIENE")), Nil, Set.empty)
    out.head.code shouldBe "hand_hygiene_2"
  }

  it should "only count clashes within the same category" in {
    val out = TermCodeGenerator.assignCodes(List(row(0, "skill", "Hand Hygiene")), List(active("competency", "hand_hygiene", "X")), Set.empty)
    out.head.code shouldBe "hand_hygiene"
  }

  it should "give two different names that slug alike distinct codes, in sheet order" in {
    val out = TermCodeGenerator.assignCodes(List(row(0, "skill", "Hand Hygiene"), row(1, "skill", "Hand-Hygiene!")), Nil, Set.empty)
    out.map(_.code) shouldBe List("hand_hygiene", "hand_hygiene_2")
  }

  it should "reuse the code of the one active term with the same name, so the row updates it" in {
    val out = TermCodeGenerator.assignCodes(List(row(0, "skill", "  hand   HYGIENE ")), List(active("skill", "hh1", "Hand Hygiene")), Set.empty)
    out.head.code shouldBe "hh1"
    out.head.codeSource shouldBe Some(TermCodeGenerator.MATCHED_BY_NAME)
  }

  it should "not match an active term whose code another row already types" in {
    // Row 1 keeps hh1 (renamed); row 0 is a new term that happens to take the old name.
    val rows = List(row(0, "skill", "Hand Hygiene"), row(1, "skill", "Hand Hygiene v2", "hh1"))
    val out = TermCodeGenerator.assignCodes(rows, List(active("skill", "hh1", "Hand Hygiene")), Set.empty)
    out.head.code shouldBe "hand_hygiene"
    out.head.codeSource shouldBe Some(TermCodeGenerator.GENERATED)
  }

  it should "flag ERR_AMBIGUOUS_NAME and leave the code blank when two active terms share the name" in {
    val out = TermCodeGenerator.assignCodes(List(row(0, "skill", "Hand Hygiene")),
      List(active("skill", "hh1", "Hand Hygiene"), active("skill", "hh2", "Hand Hygiene")), Set.empty)
    out.head.code shouldBe ""
    out.head.rowErrors.map(_.code) shouldBe List("ERR_AMBIGUOUS_NAME")
  }

  it should "produce the same codes every time for the same input, as validate and commit both rely on" in {
    val rows = List(row(0, "skill", "A"), row(1, "skill", "A!"), row(2, "competency", "A"), row(3, "skill", "B", "a_2"))
    val actives = List(active("skill", "a", "Other"))
    TermCodeGenerator.assignCodes(rows, actives, Set.empty) shouldBe TermCodeGenerator.assignCodes(rows, actives, Set.empty)
    TermCodeGenerator.assignCodes(rows, actives, Set.empty).map(_.code) shouldBe List("a_3", "a_4", "a", "a_2")
  }

  it should "match a sheet name with '&' to the name the sanitizer stored for it" in {
    val rows = List(row(0, "competencyarea", "Communication & Ethics"))
    val stored = org.sunbird.common.HtmlSanitizer.sanitizeStrict("Communication & Ethics")
    val actives = List(active("competencyarea", "communication_ethics", stored))
    val assigned = TermCodeGenerator.assignCodes(rows, actives, Set.empty)
    assigned.map(_.code) shouldBe List("communication_ethics")
    assigned.head.codeSource shouldBe Some(TermCodeGenerator.MATCHED_BY_NAME)
  }
}
