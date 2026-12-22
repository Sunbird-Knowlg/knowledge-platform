package org.sunbird.managers

import org.sunbird.common.dto.{Response, ResponseHandler}
import org.sunbird.common.exception.ResponseCode
import org.sunbird.utils.taxonomy.TaxonomyUtil

import java.util
import java.util.Locale
import scala.jdk.CollectionConverters._

/**
 * Pure classification of an uploaded term sheet against the framework's current live state, plus
 * serializing that classification into bulk/validate and bulk/commit API responses. No
 * OntologyEngineContext, no Future -- everything here is a pure function of already-fetched data
 * (TermBulkManager does all the graph reads/writes and hands the results in), which is what makes
 * classifyAndValidate directly unit-testable with plain fixtures, no mocks.
 */
object TermSheetClassifier {

  // unlinked: the term has no hasSequenceMember in-link at all, neither from a category instance nor from a
  // parent term -- what a create leaves behind when the term saved but its category link didn't.
  case class ActiveTerm(identifier: String, category: String, code: String, name: String, description: String, status: String,
                        associations: List[String] = Nil, unlinked: Boolean = false)

  /**
   * True for a term whose category link failed to save after the term itself was created. It is still found by
   * its id, so a re-upload matches it and must restore the link instead of treating the row as unchanged. A term
   * linked only from its parent term (a child in a hierarchy) is not unlinked and is left as it is.
   */
  private[managers] def missingCategoryLink(term: ActiveTerm): Boolean = term.unlinked

  private[managers] case class RowIssue(code: String, msg: String, token: Option[String] = None)

  private[managers] case class ChangeSet(metadata: List[String], associationsAdded: List[String], associationsRemoved: List[String])
  private[managers] case class PlanCreate(category: String, code: String, name: String, associations: List[String])
  private[managers] case class PlanUpdate(category: String, code: String, currentStatus: String, changes: ChangeSet)
  private[managers] case class PlanRetire(category: String, code: String)

  private[managers] case class RowOutcome(index: Int, rowType: String, category: String, code: String, status: String,
                                           errCode: Option[String] = None, errMsg: Option[String] = None,
                                           warnings: List[RowIssue] = Nil,
                                           codeSource: Option[String] = None,
                                           name: String = "")

  private[managers] case class ClassificationResult(valid: Boolean, summary: Map[String, Int],
                                                      planCreates: List[PlanCreate], planUpdates: List[PlanUpdate], planRetires: List[PlanRetire],
                                                      rows: List[RowOutcome],
                                                      creates: List[(TermSheetReader.SheetRow, List[String])],
                                                      updates: List[(ActiveTerm, TermSheetReader.SheetRow, List[String])],
                                                      retireIdentifiers: List[String],
                                                      // File-level warnings that have no data-row index to attach to
                                                      // (e.g. a skipped duplicate header row) -- surfaced at the top
                                                      // level instead of rows[]. Defaulted so existing hand-built
                                                      // ClassificationResults in tests keep compiling unmodified.
                                                      fileWarnings: List[RowIssue] = Nil)

  // Codes are compared in the slug form the term's id is built from, so `Patient Care` and `patient-care`,
  // which would get the same id, count as the same code everywhere a code is matched.
  private[managers] def normKey(category: String, code: String): (String, String) =
    (category.trim.toLowerCase(Locale.ROOT), TermCodeGenerator.slugKey(code.trim))

  private[managers] def classifyAndValidate(frameworkId: String, uploadedRows: List[TermSheetReader.SheetRow],
                                             activeTerms: List[ActiveTerm], attachedCategories: Set[String],
                                             retiredKeys: Set[(String, String)] = Set.empty,
                                             skippedHeaderRows: List[Int] = Nil): ClassificationResult = {
    // Blank codes are filled in first, so everything below works on rows that all have a code.
    val rows: List[TermSheetReader.SheetRow] = TermCodeGenerator.assignCodes(uploadedRows, activeTerms, retiredKeys)
    val attachedLower = attachedCategories.map(_.toLowerCase(Locale.ROOT))
    val activeByKey: Map[(String, String), ActiveTerm] = activeTerms.map(t => normKey(t.category, t.code) -> t).toMap
    val rowsByKey: Map[(String, String), List[TermSheetReader.SheetRow]] = rows.filter(_.code.nonEmpty).groupBy(r => normKey(r.category, r.code))

    case class Prelim(row: TermSheetReader.SheetRow, rowType: String, matched: Option[ActiveTerm],
                       errors: List[String], errMsgs: Map[String, String])

    // The UI lists terms by name only, so two terms in one category can't share a name, whatever their codes.
    val nameCounts: Map[(String, String), Int] = rows.filter(r => TermCodeGenerator.normName(r.name).nonEmpty)
      .groupBy(r => (r.category.trim.toLowerCase(Locale.ROOT), TermCodeGenerator.normName(r.name))).map { case (k, rs) => k -> rs.size }

    val prelims: List[Prelim] = rows.map { row =>
      val k = normKey(row.category, row.code)
      val isDup = row.code.nonEmpty && rowsByKey.getOrElse(k, Nil).sortBy(_.index).headOption.exists(_.index != row.index)
      val matched = if (isDup) None else activeByKey.get(k)
      val rowType = if (matched.isDefined) "update" else "create"

      val errs = scala.collection.mutable.LinkedHashMap.empty[String, String]
      if (row.category.isEmpty || !attachedLower.contains(row.category.toLowerCase(Locale.ROOT)))
        errs += "ERR_UNKNOWN_CATEGORY" -> s"Category '${row.category}' is not attached to this framework."
      val nameKey = TermCodeGenerator.normName(row.name)
      if (nameKey.isEmpty)
        errs += "ERR_TERM_NAME_REQUIRED" -> "Name is required for Term"
      else if (nameCounts.getOrElse((row.category.trim.toLowerCase(Locale.ROOT), nameKey), 0) > 1)
        errs += "ERR_DUPLICATE_NAME" -> s"More than one term in '${row.category}' is named '${row.name}'. Rename one so names are unique."
      // Normally unreachable: TermCodeGenerator fills every code except where it already recorded a row error.
      if (row.code.isEmpty && errs.isEmpty && row.rowErrors.isEmpty)
        errs += "ERR_TERM_CODE_REQUIRED" -> "Unique code is required for Term"
      if (isDup)
        errs += "ERR_DUPLICATE_CODE" -> s"Duplicate row for '${row.category}:${row.code}' in sheet."
      if (rowType == "create" && row.code.nonEmpty && retiredKeys.contains(k))
        errs += "ERR_DUPLICATE_CODE" -> s"Code '${row.category}:${row.code}' was previously used and retired -- codes are never reusable, even after retirement."
      row.rowErrors.foreach(ri => if (!errs.contains(ri.code)) errs += ri.code -> ri.msg)

      Prelim(row, rowType, matched, errs.keys.toList, errs.toMap)
    }

    val sheetIdentifiers: Map[(String, String), String] = prelims.filter(_.errors.isEmpty).map { p =>
      val cid = TaxonomyUtil.generateIdentifier(frameworkId, p.row.category)
      normKey(p.row.category, p.row.code) -> p.matched.map(_.identifier).getOrElse(TaxonomyUtil.generateIdentifier(cid, p.row.code))
    }.toMap

    val mentionedKeys: Set[(String, String)] = rows.filter(_.code.nonEmpty).map(r => normKey(r.category, r.code)).toSet
    val sheetCategories: Set[String] = rows.map(_.category.trim.toLowerCase(Locale.ROOT)).toSet
    val retireCandidates: Map[(String, String), ActiveTerm] = activeByKey.filter { case ((category, _), _) => sheetCategories.contains(category) }
    val retireList: List[ActiveTerm] = retireCandidates.keySet.diff(mentionedKeys).toList.map(retireCandidates).sortBy(t => (t.category, t.code))
    val retiredIdSet: Set[String] = retireList.map(_.identifier).toSet

    // Fallback for `category:Name` tokens: clean sheet rows by their sheet name, plus active terms the sheet
    // neither mentions nor retires. A term the sheet updates is found under its new name, not its stored one.
    val identifiersByName: Map[(String, String), List[String]] = {
      val fromSheet = prelims.filter(_.errors.isEmpty).map(p =>
        (p.row.category.trim.toLowerCase(Locale.ROOT), TermCodeGenerator.normName(p.row.name)) -> sheetIdentifiers(normKey(p.row.category, p.row.code)))
      val fromFramework = activeTerms.filterNot(t => retiredIdSet.contains(t.identifier) || mentionedKeys.contains(normKey(t.category, t.code)))
        .map(t => (t.category.trim.toLowerCase(Locale.ROOT), TermCodeGenerator.normName(t.name)) -> t.identifier)
      (fromSheet ++ fromFramework).groupBy(_._1).map { case (k, pairs) => k -> pairs.map(_._2).distinct }
    }

    // Exact (case-insensitive) code keys, for resolving links: a link that names a code as typed wins, then a
    // name, and only then a code that merely slugs the same, so a name never lands on a different term
    // whose code happens to slug like it.
    def exactKey(category: String, code: String): (String, String) = (category.trim.toLowerCase(Locale.ROOT), code.trim.toLowerCase(Locale.ROOT))
    val sheetIdByExactKey: Map[(String, String), String] = rows.filter(_.code.nonEmpty)
      .flatMap(r => sheetIdentifiers.get(normKey(r.category, r.code)).map(id => exactKey(r.category, r.code) -> id)).toMap
    val activeByExactKey: Map[(String, String), ActiveTerm] = activeTerms.map(t => exactKey(t.category, t.code) -> t).toMap

    def resolve(row: TermSheetReader.SheetRow): (List[String], List[String], List[RowIssue]) = {
      val ids = scala.collection.mutable.ListBuffer.empty[String]
      val tokensOk = scala.collection.mutable.ListBuffer.empty[String]
      val issues = scala.collection.mutable.ListBuffer.empty[RowIssue]
      val selfId = sheetIdentifiers.get(normKey(row.category, row.code))
      row.associatedTermsRaw.foreach { token =>
        val parts = token.split(":", 2)
        val k = normKey(parts(0), parts(1))
        val ek = exactKey(parts(0), parts(1))
        // A code match always wins, so sheets written with codes resolve exactly as before.
        val byExactCode = sheetIdByExactKey.get(ek)
          .orElse(activeByExactKey.get(ek).filterNot(t => retiredIdSet.contains(t.identifier)).map(_.identifier))
        val nameMatches = if (byExactCode.isDefined) Nil
          else identifiersByName.getOrElse((parts(0).trim.toLowerCase(Locale.ROOT), TermCodeGenerator.normName(parts(1))), Nil)
        val byCode = byExactCode.orElse(if (nameMatches.nonEmpty) None else sheetIdentifiers.get(k)
          .orElse(activeByKey.get(k).filterNot(t => retiredIdSet.contains(t.identifier)).map(_.identifier)))
        val byName = if (byCode.isDefined) Nil else nameMatches
        // The reader only catches a self-link against a typed code; a generated or name-matched code is
        // only known here, so check every resolved token against the row's own term.
        (byCode, byName) match {
          case (Some(id), _) if selfId.contains(id) =>
            issues += RowIssue("ERR_SELF_ASSOCIATION", s"Term '${row.category}:${row.name}' cannot associate with itself.", Some(token))
          case (Some(id), _) => ids += id; tokensOk += token
          case (None, List(id)) if selfId.contains(id) =>
            issues += RowIssue("ERR_SELF_ASSOCIATION", s"Term '${row.category}:${row.name}' cannot associate with itself.", Some(token))
          case (None, List(id)) => ids += id; tokensOk += token
          case (None, Nil) =>
            issues += RowIssue("ERR_DANGLING_ASSOCIATION", s"Associated term '$token' not found by code or name in sheet or framework.", Some(token))
          case (None, _) =>
            issues += RowIssue("ERR_AMBIGUOUS_ASSOCIATION", s"Associated term '$token' matches more than one term by name; use its code instead.", Some(token))
        }
      }
      (ids.toList, tokensOk.toList, issues.toList)
    }

    val resolvedByIndex: Map[Int, (List[String], List[String], List[RowIssue])] = prelims.map(p => p.row.index -> resolve(p.row)).toMap

    val finalized: List[(Prelim, List[String], List[String])] = prelims.map { p =>
      val (ids, tokens, dangling) = resolvedByIndex(p.row.index)
      if (p.errors.isEmpty && dangling.nonEmpty)
        (p.copy(errors = List(dangling.head.code), errMsgs = Map(dangling.head.code -> dangling.head.msg)), ids, tokens)
      else (p, ids, tokens)
    }

    val creates: List[(TermSheetReader.SheetRow, List[String])] = finalized.collect {
      case (p, ids, _) if p.rowType == "create" && p.errors.isEmpty => (p.row, ids)
    }
    // Every clean row that matched an existing term. The edge maths below needs all of them; only the ones
    // that actually change something are written, counted or listed as updates.
    val matchedRows: List[(ActiveTerm, TermSheetReader.SheetRow, List[String])] = finalized.collect {
      case (p, ids, _) if p.rowType == "update" && p.errors.isEmpty => (p.matched.get, p.row, ids)
    }
    def changes(term: ActiveTerm, row: TermSheetReader.SheetRow, ids: List[String]): Boolean =
      row.name != term.name || row.description != term.description || ids.toSet != term.associations.toSet ||
        missingCategoryLink(term)
    val updates: List[(ActiveTerm, TermSheetReader.SheetRow, List[String])] = matchedRows.filter { case (t, r, ids) => changes(t, r, ids) }
    val unchangedIndices: Set[Int] = matchedRows.filterNot { case (t, r, ids) => changes(t, r, ids) }.map(_._2.index).toSet

    val updatedIdentifiers: Set[String] = matchedRows.map(_._1.identifier).toSet
    val preEdges: Map[String, List[String]] = activeTerms.map(t => t.identifier -> t.associations).toMap
    val untouchedSurvivorEdges: Map[String, List[String]] =
      preEdges.filter { case (id, _) => !retiredIdSet.contains(id) && !updatedIdentifiers.contains(id) }
    val postEdges: Map[String, List[String]] =
      untouchedSurvivorEdges ++
        matchedRows.map { case (term, _, ids) => term.identifier -> ids } ++
        creates.map { case (row, ids) => sheetIdentifiers(normKey(row.category, row.code)) -> ids }
    def invertEdges(edges: Map[String, List[String]]): Map[String, Set[String]] =
      edges.toList.flatMap { case (src, targets) => targets.map(_ -> src) }
        .groupBy(_._1).map { case (target, srcs) => target -> srcs.map(_._2).toSet }
    val preIncoming: Map[String, Set[String]] = invertEdges(preEdges)
    val postIncoming: Map[String, Set[String]] = invertEdges(postEdges)
    def incomingCount(inverted: Map[String, Set[String]], target: String): Int = inverted.getOrElse(target, Set.empty).size
    val droppedToZero: Set[String] = postEdges.keySet.filter(id => incomingCount(preIncoming, id) > 0 && incomingCount(postIncoming, id) == 0)
    val updatedRowByIdentifier: Map[String, TermSheetReader.SheetRow] = matchedRows.map { case (term, row, _) => term.identifier -> row }.toMap
    val createRowByIdentifier: Map[String, TermSheetReader.SheetRow] = creates.map { case (row, ids) => sheetIdentifiers(normKey(row.category, row.code)) -> row }.toMap
    val untouchedTermByIdentifier: Map[String, ActiveTerm] = activeTerms.filter(t => untouchedSurvivorEdges.contains(t.identifier)).map(t => t.identifier -> t).toMap
    val rowSecondOrderByIndex: Map[Int, RowIssue] = droppedToZero.flatMap { id =>
      (updatedRowByIdentifier.get(id) orElse createRowByIdentifier.get(id)).map(row =>
        row.index -> RowIssue("WARN_SECOND_ORDER_ORPHAN", s"${row.category}:${row.code} loses its only incoming reference, retired by this commit."))
    }.toMap
    val fileSecondOrderWarnings: List[RowIssue] = droppedToZero.flatMap(untouchedTermByIdentifier.get).toList.map(t =>
      RowIssue("WARN_SECOND_ORDER_ORPHAN", s"${t.category}:${t.code} (not in this sheet) loses its only incoming reference, retired by this commit."))

    val allReferencedIds: Set[String] = finalized.flatMap(_._2).toSet

    def rowWarnings(p: Prelim, ids: List[String]): List[RowIssue] = {
      val base = p.row.rowWarnings.map(w => RowIssue(w.code, w.msg, w.token))
      val isCleanCreate = p.rowType == "create" && p.errors.isEmpty
      val selfKey = normKey(p.row.category, p.row.code)
      val referencedElsewhere = allReferencedIds.contains(sheetIdentifiers.getOrElse(selfKey, ""))
      val orphan =
        if (isCleanCreate && ids.isEmpty && !referencedElsewhere)
          List(RowIssue("WARN_ORPHAN_TERM", s"${p.row.category}:${p.row.code} has no incoming or outgoing associations."))
        else Nil
      base ++ orphan ++ rowSecondOrderByIndex.get(p.row.index).toList
    }

    val unintendedByCreateIndex: Map[Int, ActiveTerm] = retireList.flatMap { retired =>
      finalized.map(_._1).find(p => p.rowType == "create" && p.errors.isEmpty &&
        p.row.name.equalsIgnoreCase(retired.name) && p.row.description.equalsIgnoreCase(retired.description)
      ).map(p => p.row.index -> retired)
    }.toMap

    // A sheet has no codes, so renaming a row reads as "new term + old one missing": the new name is
    // created and the old term retired, and whatever linked to the old term loses it. Flag the likely
    // case: exactly one new term and exactly one retiring term in the same level under the same parents.
    val renamedByCreateIndex: Map[Int, ActiveTerm] = {
      def place(category: String, parents: List[String]) = (category.trim.toLowerCase(Locale.ROOT), parents.toSet)
      val newByPlace = finalized.collect {
        case (p, ids, _) if p.rowType == "create" && p.errors.isEmpty && !unintendedByCreateIndex.contains(p.row.index) =>
          place(p.row.category, ids) -> p.row.index
      }.groupBy(_._1)
      val retiringByPlace = retireList.filterNot(r => unintendedByCreateIndex.values.exists(_.identifier == r.identifier))
        .groupBy(r => place(r.category, r.associations))
      newByPlace.collect {
        case (k, List((_, index))) if retiringByPlace.get(k).exists(_.size == 1) => index -> retiringByPlace(k).head
      }
    }

    val rowOutcomes: List[RowOutcome] = finalized.map { case (p, ids, _) =>
      val errCode = p.errors.headOption
      val unintended = unintendedByCreateIndex.get(p.row.index).map(retired =>
        RowIssue("WARN_POSSIBLE_UNINTENDED_CODE_CHANGE",
          s"'${p.row.category}:${p.row.code}' shares its name with retiring '${retired.category}:${retired.code}' -- verify this isn't an unintended code or category change."))
        .orElse(renamedByCreateIndex.get(p.row.index).map(old =>
          RowIssue("WARN_POSSIBLE_RENAME",
            s"Renamed from '${old.name}'? A rename adds '${p.row.name}' as new and retires '${old.name}', so anything linked to '${old.name}' won't move over.")))
      val rowType = if (errCode.isEmpty && unchangedIndices.contains(p.row.index)) "unchanged" else p.rowType
      RowOutcome(p.row.index, rowType, p.row.category, p.row.code, if (errCode.isDefined) "FAILED" else "OK",
        errCode, errCode.map(c => p.errMsgs.getOrElse(c, "")), rowWarnings(p, ids) ++ unintended.toList, p.row.codeSource, p.row.name)
    }

    val tokensByIndex: Map[Int, List[String]] = finalized.map { case (p, _, tokens) => p.row.index -> tokens }.toMap
    val planCreates = creates.map { case (row, _) => PlanCreate(row.category, row.code, row.name, tokensByIndex.getOrElse(row.index, Nil)) }
    val idToToken: Map[String, String] = activeTerms.map(t => t.identifier -> s"${t.category}:${t.code}").toMap
    val planUpdates = updates.map { case (term, row, ids) =>
      val metaChanges = List(
        if (row.name != term.name) Some("name") else None,
        if (row.description != term.description) Some("description") else None,
        if (missingCategoryLink(term)) Some("categories") else None
      ).flatten
      val rowTokenById: Map[String, String] = ids.zip(tokensByIndex.getOrElse(row.index, Nil)).toMap
      val existingIds = term.associations.toSet
      val newIds = ids.toSet
      val added = ids.filterNot(existingIds.contains).map(id => rowTokenById.getOrElse(id, id))
      val removed = term.associations.filterNot(newIds.contains).map(id => idToToken.getOrElse(id, id))
      PlanUpdate(term.category, term.code, term.status, ChangeSet(metaChanges, added, removed))
    }
    val planRetires = retireList.map(t => PlanRetire(t.category, t.code))

    val fileWarnings: List[RowIssue] = skippedHeaderRows.map(r =>
      RowIssue("WARN_DUPLICATE_HEADER_ROW", s"Row $r is a duplicate of the header row and was skipped.")) ++ fileSecondOrderWarnings

    val errorCount = rowOutcomes.count(_.errCode.isDefined)
    val warningCount = rowOutcomes.map(_.warnings.size).sum + fileWarnings.size
    val summary = Map(
      "toCreate" -> creates.size,
      "toUpdate" -> updates.size,
      "toUpdateLive" -> updates.count(_._1.status == "Live"),
      "toUpdateDraft" -> updates.count(t => t._1.status == "Draft" || t._1.status == "Review"),
      "unchanged" -> unchangedIndices.size,
      "toRetire" -> retireList.size,
      "errors" -> errorCount,
      "warnings" -> warningCount,
      "codesGenerated" -> rowOutcomes.count(r => r.errCode.isEmpty && r.codeSource.contains(TermCodeGenerator.GENERATED)),
      "matchedByName" -> rowOutcomes.count(r => r.errCode.isEmpty && r.codeSource.contains(TermCodeGenerator.MATCHED_BY_NAME))
    )

    ClassificationResult(errorCount == 0, summary, planCreates, planUpdates, planRetires, rowOutcomes,
      creates, updates, retireList.map(_.identifier), fileWarnings)
  }

  /**
   * The downloaded sheet, in the same columns an admin authors (no Code), with parents linked by
   * name, so adding a row needs nothing but names. On re-upload each row finds its term again by
   * name (see TermCodeGenerator). A link falls back to `category:code` only where a name can't
   * stand in for it: it is shared by two terms in the level, or holds the `,` or `:` the
   * Associated Terms cell uses as separators.
   */
  private[managers] def buildDownloadRows(activeTerms: List[ActiveTerm], attachedCategories: Set[String]): List[List[String]] =
    if (activeTerms.nonEmpty) {
      val byIdentifier: Map[String, ActiveTerm] = activeTerms.map(t => t.identifier -> t).toMap
      val nameCounts: Map[(String, String), Int] = activeTerms
        .groupBy(t => (t.category.trim.toLowerCase(Locale.ROOT), TermCodeGenerator.normName(t.name))).map { case (k, ts) => k -> ts.size }
      val idByCodeKey: Map[(String, String), String] = activeTerms.map(t => normKey(t.category, t.code) -> t.identifier).toMap
      def link(target: ActiveTerm): String = {
        val nameIsUnique = nameCounts.getOrElse((target.category.trim.toLowerCase(Locale.ROOT), TermCodeGenerator.normName(target.name)), 0) == 1
        val nameIsSafe = target.name.trim.nonEmpty && !target.name.exists(c => c == ',' || c == ':')
        // On upload a link is looked up as a code before a name, so a name that is another term's code
        // would come back as that other term.
        val nameIsAnotherCode = idByCodeKey.get(normKey(target.category, target.name)).exists(_ != target.identifier)
        s"${target.category}:${if (nameIsUnique && nameIsSafe && !nameIsAnotherCode) target.name.trim else target.code}"
      }
      activeTerms.sortBy(t => (t.category, t.name.toLowerCase(Locale.ROOT), t.code)).map { t =>
        List(t.category, t.name, t.associations.flatMap(byIdentifier.get).map(link).mkString(","), t.description)
      }
    } else {
      attachedCategories.toList.sorted.map(category => List(category, "", "", ""))
    }

  private def toJavaWarningList(warnings: List[RowIssue]): util.List[util.Map[String, AnyRef]] =
    warnings.map[util.Map[String, AnyRef]](w => {
      val wm = new util.HashMap[String, AnyRef]()
      wm.put("code", w.code)
      wm.put("msg", w.msg)
      wm
    }).asJava

  private def toJavaRow(r: RowOutcome, termStatus: Option[String] = None): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("index", r.index.asInstanceOf[Integer])
    m.put("rowType", r.rowType)
    m.put("category", r.category)
    m.put("code", r.code)
    m.put("status", r.status)
    r.errCode.foreach(c => m.put("errCode", c))
    r.errMsg.foreach(msg => m.put("errMsg", msg))
    if (r.warnings.nonEmpty) m.put("warnings", toJavaWarningList(r.warnings))
    r.codeSource.foreach(src => m.put("codeSource", src))
    m.put("name", r.name)
    termStatus.foreach(s => m.put("termStatus", s))
    m
  }

  private def toJavaSummary(summary: Map[String, Int]): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    summary.foreach { case (k, v) => m.put(k, v.asInstanceOf[Integer]) }
    m
  }

  private def withFileWarnings(response: Response, result: ClassificationResult): Response = {
    if (result.fileWarnings.nonEmpty) response.put("fileWarnings", toJavaWarningList(result.fileWarnings))
    response
  }

  private[managers] def buildValidateResponse(result: ClassificationResult): Response = {
    val response =
      if (result.valid) ResponseHandler.OK
      else ResponseHandler.ERROR(ResponseCode.CLIENT_ERROR, "ERR_VALIDATION_FAILED", "One or more rows failed validation")
    response.put("valid", java.lang.Boolean.valueOf(result.valid))
      .put("summary", toJavaSummary(result.summary))
      // Every row that will add or change something is returned too, so the admin can see what a commit will do.
      // Unchanged rows are left out unless they carry an error or warning.
      .put("rows", result.rows.filter(r => r.errCode.isDefined || r.warnings.nonEmpty || r.rowType != "unchanged").map(r => toJavaRow(r)).asJava)
    withFileWarnings(response, result)
  }

  private[managers] def buildCommitFailureResponse(result: ClassificationResult,
                                                    createFailureByIndex: Map[Int, (String, String)] = Map.empty,
                                                    rolledBackIndices: Set[Int] = Set.empty,
                                                    errCode: String = "ERR_VALIDATION_FAILED",
                                                    errMsg: String = "One or more rows failed validation"): Response = {
    val errorCount = if (createFailureByIndex.nonEmpty) createFailureByIndex.size else result.summary.getOrElse("errors", 0)
    val summary = new util.HashMap[String, AnyRef]()
    summary.put("errors", errorCount.asInstanceOf[Integer])
    summary.put("warnings", result.summary.getOrElse("warnings", 0).asInstanceOf[Integer])
    val rows = result.rows.flatMap { r =>
      val finalRow = createFailureByIndex.get(r.index) match {
        case Some((ec, em)) => r.copy(status = "FAILED", errCode = Some(ec), errMsg = Some(em))
        case None if rolledBackIndices.contains(r.index) =>
          r.copy(status = "FAILED", errCode = Some("ERR_COMMIT_PARTIAL_WRITE"),
            errMsg = Some("This row was already written before a sibling row in this commit failed. It has " +
              "NOT been rolled back -- retiring it would permanently consume its code, since a " +
              "(framework, category, code) combination can never be reused once written, even for a Retired " +
              "term. No action is needed for this row."))
        case None => r
      }
      if (finalRow.errCode.isDefined || finalRow.warnings.nonEmpty) Some(toJavaRow(finalRow)) else None
    }.asJava
    val response = ResponseHandler.ERROR(ResponseCode.CLIENT_ERROR, errCode, errMsg)
      .put("committed", java.lang.Boolean.FALSE).put("summary", summary).put("rows", rows)
    withFileWarnings(response, result)
  }

  private[managers] def buildCommitSuccessResponse(result: ClassificationResult): Response = {
    val rows = result.rows.filter(r => r.warnings.nonEmpty || r.rowType != "unchanged").map { r =>
      val successRow = r.copy(status = "SUCCESS")
      if (r.rowType == "create") toJavaRow(successRow, Some("Live")) else toJavaRow(successRow)
    }
    val summary = new util.HashMap[String, AnyRef]()
    summary.put("created", result.creates.size.asInstanceOf[Integer])
    summary.put("updated", result.updates.size.asInstanceOf[Integer])
    summary.put("unchanged", result.summary.getOrElse("unchanged", 0).asInstanceOf[Integer])
    summary.put("retired", result.retireIdentifiers.size.asInstanceOf[Integer])
    summary.put("codesGenerated", result.summary.getOrElse("codesGenerated", 0).asInstanceOf[Integer])
    summary.put("matchedByName", result.summary.getOrElse("matchedByName", 0).asInstanceOf[Integer])
    val response = ResponseHandler.OK.put("committed", java.lang.Boolean.TRUE).put("summary", summary).put("rows", rows.asJava)
    withFileWarnings(response, result)
  }
}