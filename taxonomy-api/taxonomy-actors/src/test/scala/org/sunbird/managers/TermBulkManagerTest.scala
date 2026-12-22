package org.sunbird.managers

import org.apache.commons.csv.{CSVFormat, CSVParser, CSVPrinter, CSVRecord}
import org.scalamock.scalatest.MockFactory
import org.scalatest.{FlatSpec, Matchers}
import org.sunbird.cloudstore.StorageService
import org.sunbird.common.dto.{Request, Response}
import org.sunbird.common.exception.{ClientException, ResourceNotFoundException, ResponseCode}
import org.sunbird.graph.common.enums.{GraphDACParams, SystemProperties}
import org.sunbird.graph.dac.model.{Node, Relation, SearchConditions, SearchCriteria}
import org.sunbird.graph.service.common.DACErrorCodeConstants
import org.sunbird.graph.{GraphService, OntologyEngineContext}
import org.sunbird.utils.taxonomy.TaxonomyUtil

import java.io.{File, FileOutputStream, OutputStreamWriter}
import java.nio.charset.StandardCharsets
import java.util
import java.util.concurrent.CompletionException
import scala.collection.mutable
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters._

class TermBulkManagerTest extends FlatSpec with Matchers with MockFactory {

  "TermBulkManager.bulkUpdateTerm" should "fail a row whose identifier is not a Term, without writing it" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubEditableNcf(graphDB)

    val framework = new Node()
    framework.setIdentifier("ncf")
    framework.setNodeType("DATA_NODE")
    framework.setObjectType("Framework")
    framework.setMetadata(new util.HashMap[String, AnyRef]() {{ put("status", "Live") }})
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "ncf", *, *).returns(Future(framework)).anyNumberOfTimes()
    // graphDB.upsertNode is intentionally left un-stubbed: ScalaMock fails the test if anything is written.

    val rows = new util.ArrayList[util.Map[String, AnyRef]]()
    rows.add(updateRow("ncf", "description" -> "overwritten"))

    val response = Await.result(TermBulkManager.bulkUpdateTerm(bulkUpdateRequest(rows)), 10.seconds)
    assert(response.getResponseCode == ResponseCode.PARTIAL_SUCCESS)
    val result = response.getResult.get("results").asInstanceOf[util.List[util.Map[String, AnyRef]]].get(0)
    assert(result.get("status") == "FAILED")
    assert(result.get("errCode") == "ERR_INVALID_TERM")
  }

  it should "fail a row whose term belongs to another framework, without writing it" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubEditableNcf(graphDB)
    // ncf_extra's term: its id starts with "ncf_" but is neither linked from nor built from framework ncf.
    val foreign = termNode("ncf_extra_board_cm1", "cm1")
    foreign.setInRelations(util.Arrays.asList(new Relation("ncf_extra_board", "hasSequenceMember", "ncf_extra_board_cm1")))
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "ncf_extra_board_cm1", *, *).returns(Future(foreign)).anyNumberOfTimes()
    // graphDB.upsertNode is intentionally left un-stubbed: nothing may be written.

    val rows = new util.ArrayList[util.Map[String, AnyRef]]()
    rows.add(updateRow("ncf_extra_board_cm1", "description" -> "x"))
    val result = Await.result(TermBulkManager.bulkUpdateTerm(bulkUpdateRequest(rows)), 10.seconds)
      .getResult.get("results").asInstanceOf[util.List[util.Map[String, AnyRef]]].get(0)
    result.get("status") shouldBe "FAILED"
    result.get("errCode") shouldBe "ERR_TERM_NOT_IN_FRAMEWORK"
  }

  it should "remove every association when a row's associations list is empty" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubEditableNcf(graphDB)
    val term = termNode("ncf_board_cm1", "cm1")
    term.setOutRelations(util.Arrays.asList(new Relation("ncf_board_cm1", "associatedTo", "ncf_board_cm2")))
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "ncf_board_cm1", *, *).returns(Future(term)).anyNumberOfTimes()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(new util.ArrayList[Node]())).anyNumberOfTimes()
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).onCall((_: String, n: Node, _: Request) => Future(n)).anyNumberOfTimes()
    var removed: List[(AnyRef, AnyRef, AnyRef)] = Nil
    (graphDB.removeRelation(_: String, _: java.util.List[java.util.Map[String, AnyRef]])).expects(*, *).onCall((_: String, rels: java.util.List[java.util.Map[String, AnyRef]]) => {
      removed = removed ++ rels.asScala.map(r => (r.get("startNodeId"), r.get("endNodeId"), r.get("relation")))
      Future(new Response())
    }).anyNumberOfTimes()

    val rows = new util.ArrayList[util.Map[String, AnyRef]]()
    rows.add(updateRow("ncf_board_cm1", "associations" -> new util.ArrayList[AnyRef]()))
    val response = Await.result(TermBulkManager.bulkUpdateTerm(bulkUpdateRequest(rows)), 10.seconds)
    response.getResponseCode shouldBe ResponseCode.OK
    removed shouldBe List(("ncf_board_cm1", "ncf_board_cm2", "associatedTo"))
  }

  it should "require a framework" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val rows = new util.ArrayList[util.Map[String, AnyRef]]()
    rows.add(updateRow("ncf_board_cm1", "description" -> "x"))
    val e = intercept[ClientException](TermBulkManager.bulkUpdateTerm(bulkUpdateRequest(rows, framework = null)))
    e.getErrCode shouldBe "ERR_INVALID_FRAMEWORK_ID"
  }

  it should "reject the request before writing anything when a row is not a term with an identifier" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val rows = new util.ArrayList[util.Map[String, AnyRef]]()
    rows.add(updateRow("ncf_board_cm1", "description" -> "x"))
    rows.add(null)
    val e = intercept[ClientException](TermBulkManager.bulkUpdateTerm(bulkUpdateRequest(rows)))
    e.getErrCode shouldBe "ERR_INVALID_TERM_REQUEST"
  }

  it should "reject a row whose identifier isn't text, before writing anything" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val rows = new util.ArrayList[util.Map[String, AnyRef]]()
    rows.add(updateRow("ncf_board_cm1", "description" -> "x"))
    rows.add(updateRow("ignored", "description" -> "y")); rows.get(1).put("identifier", Integer.valueOf(123))
    val e = intercept[ClientException](TermBulkManager.bulkUpdateTerm(bulkUpdateRequest(rows)))
    e.getErrCode shouldBe "ERR_INVALID_TERM_REQUEST"
  }

  it should "reject a row that changes the term's category or hierarchy links" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    Seq("category" -> "medium", "parents" -> new util.ArrayList[AnyRef](), "categories" -> new util.ArrayList[AnyRef]()).foreach { case (k, v) =>
      val rows = new util.ArrayList[util.Map[String, AnyRef]]()
      rows.add(updateRow("ncf_board_cm1", k -> v))
      val e = intercept[ClientException](TermBulkManager.bulkUpdateTerm(bulkUpdateRequest(rows)))
      e.getErrCode shouldBe "ERR_INVALID_TERM_REQUEST"
    }
  }

  it should "refuse to update terms of a framework in review" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubEditableNcf(graphDB, status = "Review")
    val rows = new util.ArrayList[util.Map[String, AnyRef]]()
    rows.add(updateRow("ncf_board_cm1", "description" -> "x"))
    val e = intercept[ClientException](Await.result(TermBulkManager.bulkUpdateTerm(bulkUpdateRequest(rows)), 10.seconds))
    e.getErrCode shouldBe "ERR_FRAMEWORK_REVIEW_IN_PROGRESS"
  }

  it should "aggregate per-row results, reporting RESOURCE_NOT_FOUND for an identifier that doesn't resolve" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubEditableNcf(graphDB)

    val validNode = termNode("ncf_board_cm1", "cm1")
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "ncf_board_cm1", *, *).returns(Future(validNode)).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "missing_term", *, *)
      .returns(Future.failed(new CompletionException(new ResourceNotFoundException("ERR_TERM_NOT_FOUND", "Term not found"))))
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(new util.ArrayList[Node]())).anyNumberOfTimes()
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).returns(Future(validNode)).anyNumberOfTimes()

    val rows = new util.ArrayList[util.Map[String, AnyRef]]()
    rows.add(updateRow("ncf_board_cm1", "description" -> "updated"))
    rows.add(updateRow("missing_term", "description" -> "x"))

    val response = Await.result(TermBulkManager.bulkUpdateTerm(bulkUpdateRequest(rows)), 10.seconds)
    assert(response.getResponseCode == ResponseCode.PARTIAL_SUCCESS)
    val results = response.getResult.get("results").asInstanceOf[util.List[util.Map[String, AnyRef]]]
    assert(results.get(0).get("identifier") == "ncf_board_cm1")
    assert(results.get(0).get("status") == "SUCCESS")
    assert(results.get(1).get("identifier") == "missing_term")
    assert(results.get(1).get("status") == "FAILED")
    assert(results.get(1).get("errCode") == "RESOURCE_NOT_FOUND")
  }

  it should "wholesale-replace a row's associations (removeRelation for edges dropped from the row's list) and let status=Retired ride through" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubEditableNcf(graphDB)

    val dbNode = termNode("ncf_board_cm1", "cm1")
    dbNode.setOutRelations(util.Arrays.asList(associationRelation("ncf_board_cm1", "ncf_board_sk1"), associationRelation("ncf_board_cm1", "ncf_board_sk2")))
    val retireNode = termNode("ncf_board_sk3", "sk3")

    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "ncf_board_cm1", *, *).returns(Future(dbNode)).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "ncf_board_sk3", *, *).returns(Future(retireNode)).anyNumberOfTimes()
    // RelationValidator resolves each newly-added association's target by id before wiring it.
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "ncf_board_sk1", *, *).returns(Future(termNode("ncf_board_sk1", "sk1"))).anyNumberOfTimes()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(new util.ArrayList[Node]())).anyNumberOfTimes()

    val submitted = mutable.Map[String, util.Map[String, Object]]()
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).onCall((_: String, n: Node, _: Request) => {
      submitted.put(n.getIdentifier, n.getMetadata)
      Future(n)
    }).anyNumberOfTimes()

    (graphDB.createRelation(_: String, _: java.util.List[java.util.Map[String, AnyRef]])).expects(*, *).onCall((_: String, rels: java.util.List[java.util.Map[String, AnyRef]]) => {
      assert(rels.asScala.exists(_.get("endNodeId") == "ncf_board_sk1"))
      Future(new Response())
    })
    (graphDB.removeRelation(_: String, _: java.util.List[java.util.Map[String, AnyRef]])).expects(*, *).onCall((_: String, rels: java.util.List[java.util.Map[String, AnyRef]]) => {
      assert(rels.size() == 1)
      assert(rels.get(0).get("endNodeId") == "ncf_board_sk2")
      Future(new Response())
    })

    val assoc = new util.ArrayList[util.Map[String, AnyRef]]()
    assoc.add(new util.HashMap[String, AnyRef]() { { put("identifier", "ncf_board_sk1") } })
    val rows = new util.ArrayList[util.Map[String, AnyRef]]()
    rows.add(updateRow("ncf_board_cm1", "associations" -> assoc))
    rows.add(updateRow("ncf_board_sk3", "status" -> "Retired"))

    val response = Await.result(TermBulkManager.bulkUpdateTerm(bulkUpdateRequest(rows)), 10.seconds)
    assert(response.getResponseCode == ResponseCode.OK)
    assert("Retired".equals(submitted("ncf_board_sk3").get("status")))
  }

  "TermBulkManager.associateTerms" should "wire mutually-referencing rows and a row referencing a pre-existing term, regardless of array order" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()

    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "ncf_board_cm1", *, *).returns(Future(termNode("ncf_board_cm1", "cm1"))).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "ncf_board_cm2", *, *).returns(Future(termNode("ncf_board_cm2", "cm2"))).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "ncf_board_cm3", *, *).returns(Future(termNode("ncf_board_cm3", "cm3"))).anyNumberOfTimes()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(new util.ArrayList[Node]())).anyNumberOfTimes()
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).onCall((_: String, n: Node, _: Request) => Future(n)).anyNumberOfTimes()

    val createdPairs = mutable.Set[(String, String)]()
    (graphDB.createRelation(_: String, _: java.util.List[java.util.Map[String, AnyRef]])).expects(*, *).onCall((_: String, rels: java.util.List[java.util.Map[String, AnyRef]]) => {
      rels.asScala.foreach(r => createdPairs.add((r.get("startNodeId").asInstanceOf[String], r.get("endNodeId").asInstanceOf[String])))
      Future(new Response())
    }).anyNumberOfTimes()

    def associationRow(id: String, targets: String*): util.Map[String, AnyRef] = {
      val assoc = new util.ArrayList[util.Map[String, AnyRef]]()
      targets.foreach(t => assoc.add(new util.HashMap[String, AnyRef]() { { put("identifier", t) } }))
      updateRow(id, "associations" -> assoc)
    }

    val rows = new util.ArrayList[util.Map[String, AnyRef]]()
    rows.add(associationRow("ncf_board_cm1", "ncf_board_cm2"))
    rows.add(associationRow("ncf_board_cm2", "ncf_board_cm1"))
    rows.add(associationRow("ncf_board_cm3", "ncf_board_cm1"))

    val results = Await.result(TermBulkManager.associateTerms(rows), 10.seconds)
    assert(results.asScala.forall(_.get("status") == "SUCCESS"))
    assert(createdPairs.contains(("ncf_board_cm1", "ncf_board_cm2")))
    assert(createdPairs.contains(("ncf_board_cm2", "ncf_board_cm1")))
    assert(createdPairs.contains(("ncf_board_cm3", "ncf_board_cm1")))

    // Same wiring, rows submitted in reverse order -- each row's write is independent of the
    // others' completion order, so the outcome must be identical.
    val reversed = new util.ArrayList[util.Map[String, AnyRef]](rows)
    java.util.Collections.reverse(reversed)
    val reversedResults = Await.result(TermBulkManager.associateTerms(reversed), 10.seconds)
    assert(reversedResults.asScala.forall(_.get("status") == "SUCCESS"))
    assert(createdPairs.contains(("ncf_board_cm1", "ncf_board_cm2")))
    assert(createdPairs.contains(("ncf_board_cm2", "ncf_board_cm1")))
  }

  private def noLoop(): util.Map[String, Object] = {
    val loopResult = new util.HashMap[String, Object]()
    loopResult.put(GraphDACParams.loop.name, new java.lang.Boolean(false))
    loopResult
  }

  private def context(): util.Map[String, AnyRef] = new util.HashMap[String, AnyRef]() {
    {
      put("graph_id", "domain")
      put("version", "1.0")
      put("objectType", "Term")
      put("schemaName", "term")
    }
  }

  private def bulkUpdateRequest(terms: util.List[util.Map[String, AnyRef]], framework: String = "ncf"): Request = {
    val request = new Request()
    request.setContext(context())
    request.setObjectType("Term")
    if (framework != null) request.put("framework", framework)
    request.put("terms", terms)
    request
  }

  // Framework "ncf", editable, for the bulk update tests; its terms are ncf_board_<code>.
  private def stubEditableNcf(graphDB: GraphService, status: String = "Draft"): Unit = {
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "ncf.img", *, *).returns(notFoundFailure()).anyNumberOfTimes()
    val fw = new Node(); fw.setIdentifier("ncf"); fw.setNodeType("DATA_NODE"); fw.setObjectType("Framework")
    fw.setMetadata(new util.HashMap[String, AnyRef]() { { put("status", status) } })
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "ncf", *, *).returns(Future(fw)).anyNumberOfTimes()
  }

  private def updateRow(identifier: String, fields: (String, AnyRef)*): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put("identifier", identifier)
    fields.foreach { case (k, v) => m.put(k, v) }
    m
  }

  private def termNode(identifier: String, code: String): Node = {
    val node = new Node()
    node.setIdentifier(identifier)
    node.setNodeType("DATA_NODE")
    node.setObjectType("Term")
    node.setMetadata(new util.HashMap[String, AnyRef]() {
      {
        put("identifier", identifier)
        put("objectType", "Term")
        put("code", code)
        put("name", code)
        put("category", "board")
        put("versionKey", "12345")
      }
    })
    node
  }

  private def associationRelation(start: String, end: String): Relation = {
    val r = new Relation(start, "associatedTo", end)
    r.setStartNodeObjectType("Term")
    r.setEndNodeObjectType("Term")
    r
  }

  // ===================================================================================
  // classifyAndValidate -- pure, no mocks
  // ===================================================================================

  private def sheetRow(idx: Int, category: String, name: String, code: String,
                        assoc: List[String] = Nil, description: String = "",
                        rowErrors: List[TermSheetReader.RowIssue] = Nil,
                        rowWarnings: List[TermSheetReader.RowIssue] = Nil): TermSheetReader.SheetRow =
    TermSheetReader.SheetRow(idx, category, name, code, description, assoc, rowErrors, rowWarnings)

  private def activeTerm(id: String, category: String, code: String, name: String, status: String = "Live", description: String = ""): TermSheetClassifier.ActiveTerm =
    TermSheetClassifier.ActiveTerm(id, category, code, name, description, status)

  "TermSheetClassifier.classifyAndValidate" should "flag two typed codes that give the same term id as duplicates" in {
    // "Patient Care" and "patient-care" both become the id fw1_competency_patient-care.
    val rows = List(sheetRow(0, "competency", "First", "Patient Care"), sheetRow(1, "competency", "Second", "patient-care"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency"))
    result.valid shouldBe false
    result.rows.find(_.index == 1).get.errCode shouldBe Some("ERR_DUPLICATE_CODE")
  }

  it should "match a typed code to the active term whose code gives the same id" in {
    val active = List(activeTerm("fw1_competency_patient-care", "competency", "patient-care", "Patient Care"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", List(sheetRow(0, "competency", "Patient Care", "Patient Care")), active, Set("competency"))
    result.valid shouldBe true
    result.summary("toCreate") shouldBe 0
    result.summary("unchanged") shouldBe 1
  }

  it should "reject a typed code that gives the same id as a retired term's code" in {
    val retired = Set(TermSheetClassifier.normKey("competency", "patient-care"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", List(sheetRow(0, "competency", "New", "Patient Care")), Nil, Set("competency"), retired)
    result.valid shouldBe false
    result.rows.head.errCode shouldBe Some("ERR_DUPLICATE_CODE")
  }

  it should "resolve a link written as a name to that name's term, not to another term whose code slugs the same" in {
    val a = activeTerm("fw1_competency_hand-hygiene", "competency", "hand-hygiene", "Hand Washing")
    val b = activeTerm("fw1_competency_hh2", "competency", "hh2", "Hand Hygiene")
    val skill = sheetRow(0, "skill", "S", "s", assoc = List("competency:Hand Hygiene"))
    val rows = List(skill, sheetRow(1, "competency", "Hand Washing", "hand-hygiene"), sheetRow(2, "competency", "Hand Hygiene", "hh2"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, List(a, b), Set("competency", "skill"))
    result.valid shouldBe true
    result.creates.find(_._1.code == "s").get._2 shouldBe List("fw1_competency_hh2")
  }

  it should "still resolve a link written as the exact code first" in {
    val a = activeTerm("fw1_competency_hand-hygiene", "competency", "hand-hygiene", "Hand Washing")
    val skill = sheetRow(0, "skill", "S", "s", assoc = List("competency:HAND-HYGIENE"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", List(skill, sheetRow(1, "competency", "Hand Washing", "hand-hygiene")), List(a), Set("competency", "skill"))
    result.creates.find(_._1.code == "s").get._2 shouldBe List("fw1_competency_hand-hygiene")
  }

  it should "match a name with markup to the term saved under the plain name" in {
    val active = List(activeTerm("fw1_competency_hand_hygiene", "competency", "hand_hygiene", "Hand Hygiene"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", List(sheetRow(0, "competency", "<b>Hand Hygiene</b>", "")), active, Set("competency"))
    result.summary("toCreate") shouldBe 0
    result.summary("toRetire") shouldBe 0
    result.summary("matchedByName") shouldBe 1
  }

  it should "treat a matched term with no sequence link as an update, and a linked one as unchanged" in {
    val unlinked = activeTerm("fw1_competency_cm1", "competency", "cm1", "CM1").copy(unlinked = true)
    val linked = activeTerm("fw1_competency_cm2", "competency", "cm2", "CM2")
    val rows = List(sheetRow(0, "competency", "CM1", "cm1"), sheetRow(1, "competency", "CM2", "cm2"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, List(unlinked, linked), Set("competency"))
    result.valid shouldBe true
    result.updates.map(_._1.identifier) shouldBe List("fw1_competency_cm1")
    result.planUpdates.head.changes.metadata shouldBe List("categories")
    result.summary("unchanged") shouldBe 1
  }

  it should "classify a matched row as update, an unmatched row as create, and an unmentioned active term as retire" in {
    val active = List(activeTerm("fw1_competency_cm1", "competency", "cm1", "Old CM1"), activeTerm("fw1_competency_cm2", "competency", "cm2", "CM2"))
    val rows = List(sheetRow(0, "competency", "New CM1", "cm1"), sheetRow(1, "competency", "CM3", "cm3"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency"))
    result.valid shouldBe true
    result.creates.map(_._1.code) shouldBe List("cm3")
    result.updates.map(_._2.code) shouldBe List("cm1")
    result.retireIdentifiers shouldBe List("fw1_competency_cm2")
    result.summary("toCreate") shouldBe 1
    result.summary("toUpdate") shouldBe 1
    result.summary("toRetire") shouldBe 1
  }

  it should "flag ERR_UNKNOWN_CATEGORY for a row whose category isn't attached to the framework, and never invent a create/update for it" in {
    val result = TermSheetClassifier.classifyAndValidate("fw1", List(sheetRow(0, "unknown", "X", "x1")), Nil, Set("competency"))
    result.valid shouldBe false
    result.rows.head.errCode shouldBe Some("ERR_UNKNOWN_CATEGORY")
    result.creates shouldBe empty
  }

  it should "match category/code case-insensitively even under a Turkish default locale (Locale.ROOT folding, never default-locale toLowerCase)" in {
    // Turkish case-folding maps 'I' -> dotless 'ı', not 'i' -- a bare toLowerCase() here would make
    // "SKILL" fail to match the attached "skill" category on a JVM running under this locale.
    val originalLocale = java.util.Locale.getDefault
    java.util.Locale.setDefault(new java.util.Locale("tr", "TR"))
    try {
      val result = TermSheetClassifier.classifyAndValidate("fw1", List(sheetRow(0, "SKILL", "X", "sk1")), Nil, Set("skill"))
      result.rows.head.errCode shouldBe None
    } finally {
      java.util.Locale.setDefault(originalLocale)
    }
  }

  it should "flag ERR_TERM_NAME_REQUIRED for a row with a blank name, with or without a code" in {
    val rows = List(sheetRow(0, "competency", "", ""), sheetRow(1, "competency", " ", "cm1"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency"))
    result.valid shouldBe false
    result.rows.map(_.errCode) shouldBe List(Some("ERR_TERM_NAME_REQUIRED"), Some("ERR_TERM_NAME_REQUIRED"))
  }

  it should "create a row with a blank code under a code generated from its name, reported as generated" in {
    val result = TermSheetClassifier.classifyAndValidate("fw1", List(sheetRow(0, "competency", "Patient Safety", "")), Nil, Set("competency"))
    result.valid shouldBe true
    result.creates.map(_._1.code) shouldBe List("patient_safety")
    result.rows.head.code shouldBe "patient_safety"
    result.rows.head.codeSource shouldBe Some("generated")
    result.summary("codesGenerated") shouldBe 1
    result.summary("matchedByName") shouldBe 0
  }

  it should "update, not copy-and-retire, an existing term when a blank-code row carries its name" in {
    val active = List(activeTerm("fw1_competency_ps1", "competency", "ps1", "Patient Safety"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", List(sheetRow(0, "competency", "Patient Safety", "", description = "new")), active, Set("competency"))
    result.valid shouldBe true
    result.creates shouldBe empty
    result.updates.map(_._1.identifier) shouldBe List("fw1_competency_ps1")
    result.retireIdentifiers shouldBe empty
    result.rows.head.codeSource shouldBe Some("matchedByName")
    result.summary("matchedByName") shouldBe 1
  }

  it should "only create the new rows when the original code-less sheet is uploaded again with one row added" in {
    val firstUpload = List(
      sheetRow(0, "competency", "Patient Safety", ""),
      sheetRow(1, "skill", "Hand Hygiene", "", assoc = List("competency:Patient Safety")))
    val first = TermSheetClassifier.classifyAndValidate("fw1", firstUpload, Nil, Set("competency", "skill"))
    first.valid shouldBe true
    // What the first commit leaves in the graph.
    val cid = TaxonomyUtil.generateIdentifier("fw1", "competency")
    val sid = TaxonomyUtil.generateIdentifier("fw1", "skill")
    val active = List(
      activeTerm(TaxonomyUtil.generateIdentifier(cid, "patient_safety"), "competency", "patient_safety", "Patient Safety"),
      TermSheetClassifier.ActiveTerm(TaxonomyUtil.generateIdentifier(sid, "hand_hygiene"), "skill", "hand_hygiene", "Hand Hygiene", "", "Live",
        associations = List(TaxonomyUtil.generateIdentifier(cid, "patient_safety"))))

    val second = TermSheetClassifier.classifyAndValidate("fw1",
      firstUpload :+ sheetRow(2, "skill", "Wound Care", "", assoc = List("competency:Patient Safety")), active, Set("competency", "skill"))
    second.valid shouldBe true
    second.creates.map(_._1.code) shouldBe List("wound_care")
    // Matched by name and nothing about them changed, so they are neither written nor counted as updates.
    second.updates shouldBe empty
    second.summary("toUpdate") shouldBe 0
    second.summary("unchanged") shouldBe 2
    second.retireIdentifiers shouldBe empty
  }

  it should "update by name when a downloaded row's code was cleared but its name left as is" in {
    val active = List(activeTerm("fw1_competency_cm1", "competency", "cm1", "Infection Control"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", List(sheetRow(0, "competency", "Infection Control", "")), active, Set("competency"))
    result.rows.head.code shouldBe "cm1"
    result.rows.head.rowType shouldBe "unchanged"
    result.creates shouldBe empty
    result.retireIdentifiers shouldBe empty
  }

  it should "flag ERR_AMBIGUOUS_NAME when a blank-code row's name matches two existing terms" in {
    val active = List(activeTerm("fw1_competency_a", "competency", "a", "Same"), activeTerm("fw1_competency_b", "competency", "b", "Same"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", List(sheetRow(0, "competency", "Same", "")), active, Set("competency"))
    result.valid shouldBe false
    result.rows.head.errCode shouldBe Some("ERR_AMBIGUOUS_NAME")
  }

  it should "flag ERR_DUPLICATE_NAME on both rows when two rows in one category share a name, with or without codes" in {
    val codeless = List(sheetRow(0, "skill", "Documentation", ""), sheetRow(1, "skill", " documentation ", ""))
    val typed = List(sheetRow(0, "skill", "Documentation", "d1"), sheetRow(1, "skill", "Documentation", "d2"))
    val mixed = List(sheetRow(0, "skill", "Documentation", "d1"), sheetRow(1, "skill", "Documentation", ""))
    Seq(codeless, typed, mixed).foreach { rows =>
      val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("skill"))
      result.valid shouldBe false
      result.rows.map(_.errCode) shouldBe List(Some("ERR_DUPLICATE_NAME"), Some("ERR_DUPLICATE_NAME"))
    }
  }

  it should "allow the same name in two different categories" in {
    val rows = List(sheetRow(0, "competency", "Documentation", "", assoc = List("skill:Documentation")), sheetRow(1, "skill", "Documentation", ""))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency", "skill"))
    result.valid shouldBe true
    result.creates should have size 2
  }

  it should "link a category:Name token to a sheet row by its name" in {
    val rows = List(sheetRow(0, "competency", "Patient Safety", ""), sheetRow(1, "skill", "Hand Hygiene", "", assoc = List("competency:patient  safety")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency", "skill"))
    result.valid shouldBe true
    val psId = TaxonomyUtil.generateIdentifier(TaxonomyUtil.generateIdentifier("fw1", "competency"), "patient_safety")
    result.creates.find(_._1.name == "Hand Hygiene").get._2 shouldBe List(psId)
  }

  it should "link a category:Name token to an existing term in a category the sheet doesn't touch" in {
    val active = List(activeTerm("fw1_competency_ps1", "competency", "ps1", "Patient Safety"))
    val rows = List(sheetRow(0, "skill", "Hand Hygiene", "", assoc = List("competency:Patient Safety")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency", "skill"))
    result.valid shouldBe true
    result.creates.head._2 shouldBe List("fw1_competency_ps1")
  }

  it should "find an updated term by its new name in the sheet, not its stored one" in {
    val active = List(activeTerm("fw1_competency_ps1", "competency", "ps1", "Old Name"))
    val rows = List(sheetRow(0, "competency", "New Name", "ps1"), sheetRow(1, "skill", "Hand Hygiene", "", assoc = List("competency:New Name")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency", "skill"))
    result.valid shouldBe true
    result.creates.head._2 shouldBe List("fw1_competency_ps1")
  }

  it should "prefer a code match over a name match for the same token" in {
    // Token competency:alpha is cm2's code and also cm1's name: the code wins.
    val rows = List(sheetRow(0, "competency", "alpha", "cm1"), sheetRow(1, "competency", "Beta", "alpha"),
      sheetRow(2, "skill", "S", "", assoc = List("competency:alpha")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency", "skill"))
    result.valid shouldBe true
    val alphaCodeId = TaxonomyUtil.generateIdentifier(TaxonomyUtil.generateIdentifier("fw1", "competency"), "alpha")
    result.creates.find(_._1.name == "S").get._2 shouldBe List(alphaCodeId)
  }

  it should "flag ERR_AMBIGUOUS_ASSOCIATION when a name token matches two terms" in {
    // Two existing terms share a name in an untouched category, so the name can't pick one.
    val active = List(activeTerm("fw1_competency_a", "competency", "a", "Same"), activeTerm("fw1_competency_b", "competency", "b", "Same"))
    val rows = List(sheetRow(0, "skill", "S", "", assoc = List("competency:Same")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency", "skill"))
    result.rows.head.errCode shouldBe Some("ERR_AMBIGUOUS_ASSOCIATION")
  }

  it should "flag ERR_SELF_ASSOCIATION when a row links to itself by name" in {
    val rows = List(sheetRow(0, "competency", "Patient Safety", "", assoc = List("competency:Patient Safety")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency"))
    result.rows.head.errCode shouldBe Some("ERR_SELF_ASSOCIATION")
  }

  it should "flag ERR_SELF_ASSOCIATION when a name-matched row links to its own existing code" in {
    // The row has no code, so the reader can't see the self-link; it gets ps1 by name and then points at ps1.
    val active = List(activeTerm("fw1_competency_ps1", "competency", "ps1", "Patient Safety"))
    val rows = List(sheetRow(0, "competency", "Patient Safety", "", assoc = List("competency:ps1")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency"))
    result.rows.head.errCode shouldBe Some("ERR_SELF_ASSOCIATION")
    result.valid shouldBe false
    result.updates shouldBe empty
  }

  it should "flag ERR_SELF_ASSOCIATION when a row links to the code generated for it" in {
    val rows = List(sheetRow(0, "competency", "Patient Safety", "", assoc = List("competency:patient_safety")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency"))
    result.rows.head.code shouldBe "patient_safety"
    result.rows.head.errCode shouldBe Some("ERR_SELF_ASSOCIATION")
    result.creates shouldBe empty
  }

  it should "still link a blank-code row to another term by that term's code" in {
    val active = List(activeTerm("fw1_competency_ps1", "competency", "ps1", "Patient Safety"))
    val rows = List(
      sheetRow(0, "competency", "Patient Safety", ""),
      sheetRow(1, "skill", "Hand Hygiene", "", assoc = List("competency:ps1")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency", "skill"))
    result.rows.flatMap(_.errCode) shouldBe empty
    result.creates.map { case (row, ids) => row.name -> ids } shouldBe List("Hand Hygiene" -> List("fw1_competency_ps1"))
  }

  it should "flag ERR_DANGLING_ASSOCIATION when a token matches neither a code nor a name" in {
    val rows = List(sheetRow(0, "skill", "S", "", assoc = List("competency:Nothing Here")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency", "skill"))
    result.rows.head.errCode shouldBe Some("ERR_DANGLING_ASSOCIATION")
  }

  it should "give validate and commit the same codes for the same sheet and graph state" in {
    val rows = List(sheetRow(0, "skill", "Hand Hygiene", ""), sheetRow(1, "skill", "Wound Care", ""))
    val active = List(activeTerm("fw1_skill_hand_hygiene", "skill", "hand_hygiene", "Something Else"))
    val a = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("skill"), Set("skill" -> "wound_care"))
    val b = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("skill"), Set("skill" -> "wound_care"))
    a.creates.map(_._1.code) shouldBe List("hand_hygiene_2", "wound_care_2")
    b.creates.map(_._1.code) shouldBe a.creates.map(_._1.code)
  }

  it should "count a matched row as unchanged, not an update, when its name, description and links are all the same" in {
    val active = List(activeTerm("fw1_competency_cm1", "competency", "cm1", "CM1", description = "d"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", List(sheetRow(0, "competency", "CM1", "cm1", description = "d")), active, Set("competency"))
    result.valid shouldBe true
    result.updates shouldBe empty
    result.summary("toUpdate") shouldBe 0
    result.summary("unchanged") shouldBe 1
    result.rows.head.rowType shouldBe "unchanged"
  }

  it should "count a matched row as an update when only its links change" in {
    val active = List(activeTerm("fw1_competency_cm1", "competency", "cm1", "CM1"), activeTerm("fw1_competency_cm2", "competency", "cm2", "CM2"))
    val rows = List(sheetRow(0, "competency", "CM1", "cm1", assoc = List("competency:cm2")), sheetRow(1, "competency", "CM2", "cm2"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency"))
    result.updates.map(_._1.code) shouldBe List("cm1")
    result.summary("toUpdate") shouldBe 1
    result.summary("unchanged") shouldBe 1
  }

  "TermSheetClassifier.buildValidateResponse" should "list every row that adds or changes something, with its name, and leave clean unchanged rows out" in {
    val active = List(activeTerm("fw1_competency_cm1", "competency", "cm1", "Same"), activeTerm("fw1_competency_cm2", "competency", "cm2", "Old"))
    val rows = List(sheetRow(0, "competency", "Same", "cm1"), sheetRow(1, "competency", "Renamed", "cm2"),
      sheetRow(2, "competency", "Patient Safety", "", assoc = List("competency:cm1")))
    val response = TermSheetClassifier.buildValidateResponse(TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency")))
    val out = response.getResult.get("rows").asInstanceOf[util.List[util.Map[String, AnyRef]]].asScala
    out.map(r => r.get("name") -> r.get("rowType")).toSet shouldBe Set("Renamed" -> "update", "Patient Safety" -> "create")
    response.getResult.get("summary").asInstanceOf[util.Map[String, AnyRef]].get("unchanged") shouldBe 1
  }

  it should "flag ERR_DUPLICATE_CODE on the second occurrence of an in-sheet (category,code) duplicate, leaving the first clean" in {
    val rows = List(sheetRow(0, "competency", "CM1", "cm1"), sheetRow(1, "competency", "CM1 dup", "cm1"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency"))
    result.rows(0).errCode shouldBe None
    result.rows(1).errCode shouldBe Some("ERR_DUPLICATE_CODE")
  }

  it should "flag ERR_DANGLING_ASSOCIATION when a token names a (category,code) absent from both sheet and framework" in {
    val rows = List(sheetRow(0, "competency", "CM1", "cm1", assoc = List("skill:doesnotexist")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency", "skill"))
    result.valid shouldBe false
    result.rows.head.errCode shouldBe Some("ERR_DANGLING_ASSOCIATION")
  }

  it should "carry forward a TermSheetReader-level row error (e.g. malformed association) as this row's errCode" in {
    val rows = List(sheetRow(0, "competency", "CM1", "cm1", rowErrors = List(TermSheetReader.RowIssue("ERR_MALFORMED_ASSOCIATION", "bad token"))))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency"))
    result.rows.head.errCode shouldBe Some("ERR_MALFORMED_ASSOCIATION")
  }

  it should "resolve a forward reference to a sibling create row using its deterministic identifier, no second pass needed" in {
    val rows = List(
      sheetRow(0, "competency", "CM1", "cm1", assoc = List("competency:cm2")),
      sheetRow(1, "competency", "CM2", "cm2")
    )
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency"))
    result.valid shouldBe true
    val cm2Identifier = TaxonomyUtil.generateIdentifier(TaxonomyUtil.generateIdentifier("fw1", "competency"), "cm2")
    result.creates.find(_._1.code == "cm1").get._2 shouldBe List(cm2Identifier)
  }

  it should "warn WARN_ORPHAN_TERM for a create row with no associations that no other row references" in {
    val result = TermSheetClassifier.classifyAndValidate("fw1", List(sheetRow(0, "competency", "CM3", "cm3")), Nil, Set("competency"))
    result.rows.head.warnings.map(_.code) should contain("WARN_ORPHAN_TERM")
  }

  it should "flag ERR_DANGLING_ASSOCIATION when a row still references a term being retired by omission in this same commit" in {
    // Mirrors csv-scenarios.md's "retire a hub row that has its own children": CA1 stays, but still
    // lists a hub (CM1/here cm2) that this same commit retires by omission -- that must be a hard
    // block, not a silent resolve or a mere warning.
    val active = List(activeTerm("fw1_competency_cm1", "competency", "cm1", "CM1"), activeTerm("fw1_competency_cm2", "competency", "cm2", "CM2"))
    // cm2 isn't mentioned anywhere in the sheet -> retired by omission; cm1 still references it.
    val rows = List(sheetRow(0, "competency", "CM1", "cm1", assoc = List("competency:cm2")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency"))
    result.retireIdentifiers should contain("fw1_competency_cm2")
    result.valid shouldBe false
    result.rows.head.errCode shouldBe Some("ERR_DANGLING_ASSOCIATION")
  }

  it should "warn WARN_SECOND_ORDER_ORPHAN (cross-reference case) when a sheet row's ONLY incoming reference came from a hub that is retired by omission -- the row itself carries no association of its own" in {
    val t = TermSheetClassifier.ActiveTerm("fw1_competency_t", "competency", "t", "T", "", "Live")
    // h references t but is never mentioned in the sheet -> retired by omission, so t's only incoming reference disappears.
    val h = TermSheetClassifier.ActiveTerm("fw1_competency_h", "competency", "h", "H", "", "Live", associations = List("fw1_competency_t"))
    val rows = List(sheetRow(0, "competency", "T", "t")) // unchanged, no association of its own
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, List(t, h), Set("competency"))
    result.retireIdentifiers should contain("fw1_competency_h")
    result.rows.head.warnings.map(_.code) should contain("WARN_SECOND_ORDER_ORPHAN")
  }

  it should "NOT warn WARN_SECOND_ORDER_ORPHAN when a retired hub's target still has another live referrer" in {
    val t = TermSheetClassifier.ActiveTerm("fw1_competency_t", "competency", "t", "T", "", "Live")
    val h = TermSheetClassifier.ActiveTerm("fw1_competency_h", "competency", "h", "H", "", "Live", associations = List("fw1_competency_t"))
    // A second, sheet-mentioned row also references t -- t keeps an incoming reference even after h retires.
    val rows = List(sheetRow(0, "competency", "T", "t"), sheetRow(1, "competency", "OTHER", "o", assoc = List("competency:t")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, List(t, h), Set("competency"))
    result.retireIdentifiers should contain("fw1_competency_h")
    result.rows.find(_.code == "t").get.warnings.map(_.code) should not contain "WARN_SECOND_ORDER_ORPHAN"
  }

  it should "warn WARN_POSSIBLE_UNINTENDED_CODE_CHANGE when a retiring term and a same-category create row share an exact name" in {
    val active = List(activeTerm("fw1_competency_cm1", "competency", "cm1", "Infection Control"))
    val rows = List(sheetRow(0, "competency", "Infection Control", "cm1b")) // new code, same name+category as the retiring term
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency"))
    result.retireIdentifiers shouldBe List("fw1_competency_cm1")
    result.rows.head.warnings.map(_.code) should contain("WARN_POSSIBLE_UNINTENDED_CODE_CHANGE")
  }

  it should "warn WARN_POSSIBLE_UNINTENDED_CODE_CHANGE for a name+description match even when the create row's category differs from the retiring term's category" in {
    val active = List(activeTerm("fw1_competency_cm1", "competency", "cm1", "Infection Control"))
    val rows = List(
      sheetRow(0, "skill", "Infection Control", "sk1"), // different category, same name as the retiring term
      sheetRow(1, "competency", "Unrelated", "cm9")
    )
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency", "skill"))
    result.retireIdentifiers shouldBe List("fw1_competency_cm1")
    result.rows.head.warnings.map(_.code) should contain("WARN_POSSIBLE_UNINTENDED_CODE_CHANGE")
  }

  it should "NOT retire an active term whose category is attached to the framework but never mentioned anywhere in the uploaded sheet" in {
    val active = List(activeTerm("fw1_competency_cm1", "competency", "cm1", "CM1"))
    val rows = List(sheetRow(0, "skill", "SK1", "sk1"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency", "skill"))
    result.retireIdentifiers shouldBe empty
    result.summary("toRetire") shouldBe 0
  }

  it should "report a real added/removed association diff for an update row, not the row's whole resolved list" in {
    val active = List(
      TermSheetClassifier.ActiveTerm("fw1_competency_cm1", "competency", "cm1", "CM1", "", "Live", associations = List("fw1_skill_sk1")),
      TermSheetClassifier.ActiveTerm("fw1_skill_sk1", "skill", "sk1", "SK1", "", "Live"),
      TermSheetClassifier.ActiveTerm("fw1_skill_sk2", "skill", "sk2", "SK2", "", "Live")
    )
    // Row drops sk1 (still has its own row, just no longer referenced) and picks up sk2 -- a real
    // diff, not the full resolved list. sk1/sk2 each need their own sheet row too, or they'd be
    // classified as retired-by-omission (no row of their own) and the reference to sk2 would then
    // be a dangling reference to a term this same commit is retiring.
    val rows = List(
      sheetRow(0, "competency", "CM1", "cm1", assoc = List("skill:sk2")),
      sheetRow(1, "skill", "SK1", "sk1"),
      sheetRow(2, "skill", "SK2", "sk2")
    )
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency", "skill"))
    result.valid shouldBe true
    val update = result.planUpdates.find(u => u.category == "competency" && u.code == "cm1").get
    update.changes.associationsAdded shouldBe List("skill:sk2")
    update.changes.associationsRemoved shouldBe List("skill:sk1")
  }

  it should "report no added/removed associations when a matched row's associations are unchanged from what's already live" in {
    val active = List(
      TermSheetClassifier.ActiveTerm("fw1_competency_cm1", "competency", "cm1", "CM1", "", "Live", associations = List("fw1_skill_sk1")),
      TermSheetClassifier.ActiveTerm("fw1_skill_sk1", "skill", "sk1", "SK1", "", "Live")
    )
    // sk1 needs its own row too, or it would be retired-by-omission and cm1's reference to it
    // would become a dangling reference instead of an unchanged association.
    val rows = List(
      sheetRow(0, "competency", "CM1", "cm1", assoc = List("skill:sk1")),
      sheetRow(1, "skill", "SK1", "sk1")
    )
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency", "skill"))
    // Nothing changed, so the row is counted as unchanged and left out of the update plan entirely.
    result.planUpdates.find(u => u.category == "competency" && u.code == "cm1") shouldBe None
    result.summary("unchanged") shouldBe 2
    result.summary("toUpdate") shouldBe 0
  }

  it should "count a Review-status match under toUpdateDraft, not toUpdateLive, so toUpdateLive+toUpdateDraft never undercounts toUpdate" in {
    val active = List(activeTerm("fw1_competency_cm1", "competency", "cm1", "CM1", status = "Review"))
    val rows = List(sheetRow(0, "competency", "CM1 edited", "cm1"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency"))
    result.summary("toUpdate") shouldBe 1
    result.summary("toUpdateLive") shouldBe 0
    result.summary("toUpdateDraft") shouldBe 1
  }

  it should "surface a mid-sheet duplicate header row as a file-level WARN_DUPLICATE_HEADER_ROW, counted in summary.warnings, not silently dropped" in {
    // An update row (matched active term, no association changes) so the row itself carries no
    // warning of its own -- isolates the header-row warning's count/visibility.
    val active = List(activeTerm("fw1_competency_cm1", "competency", "cm1", "CM1"))
    val rows = List(sheetRow(0, "competency", "CM1", "cm1"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency"), skippedHeaderRows = List(3))
    result.fileWarnings.map(_.code) shouldBe List("WARN_DUPLICATE_HEADER_ROW")
    result.rows.head.warnings shouldBe empty
    result.summary("warnings") shouldBe 1
  }

  it should "NOT warn WARN_POSSIBLE_UNINTENDED_CODE_CHANGE when only the Name matches but the Description differs" in {
    val active = List(activeTerm("fw1_competency_cm1", "competency", "cm1", "Infection Control", description = "old desc"))
    val rows = List(sheetRow(0, "competency", "Infection Control", "cm1b", description = "a completely different description"))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency"))
    result.rows.head.warnings.map(_.code) should not contain "WARN_POSSIBLE_UNINTENDED_CODE_CHANGE"
  }

  it should "warn WARN_POSSIBLE_RENAME when one new term and one retiring term sit in the same level under the same parents" in {
    val active = List(
      activeTerm("fw1_competency_pa", "competency", "pa", "Patient Assessment"),
      activeTerm("fw1_skill_pain", "skill", "pain_assessment", "Pain Assessment").copy(associations = List("fw1_competency_pa")))
    val rows = List(
      sheetRow(0, "competency", "Patient Assessment", ""),
      sheetRow(1, "skill", "Pain Evaluation", "", assoc = List("competency:Patient Assessment")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency", "skill"))
    result.retireIdentifiers shouldBe List("fw1_skill_pain")
    val warning = result.rows.find(_.name == "Pain Evaluation").get.warnings.find(_.code == "WARN_POSSIBLE_RENAME")
    warning.map(_.msg).get should include("Pain Assessment")
    result.valid shouldBe true
  }

  it should "NOT warn WARN_POSSIBLE_RENAME when two new terms share the place of the one retiring term" in {
    val active = List(
      activeTerm("fw1_competency_pa", "competency", "pa", "Patient Assessment"),
      activeTerm("fw1_skill_pain", "skill", "pain_assessment", "Pain Assessment").copy(associations = List("fw1_competency_pa")))
    val rows = List(
      sheetRow(0, "competency", "Patient Assessment", ""),
      sheetRow(1, "skill", "Pain Evaluation", "", assoc = List("competency:Patient Assessment")),
      sheetRow(2, "skill", "Pain Scoring", "", assoc = List("competency:Patient Assessment")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency", "skill"))
    result.rows.flatMap(_.warnings).map(_.code) should not contain "WARN_POSSIBLE_RENAME"
  }

  it should "NOT warn WARN_POSSIBLE_RENAME when the new term sits under a different parent from the retiring one" in {
    val active = List(
      activeTerm("fw1_competency_pa", "competency", "pa", "Patient Assessment"),
      activeTerm("fw1_competency_ic", "competency", "ic", "Infection Control"),
      activeTerm("fw1_skill_pain", "skill", "pain_assessment", "Pain Assessment").copy(associations = List("fw1_competency_pa")))
    val rows = List(
      sheetRow(0, "competency", "Patient Assessment", ""),
      sheetRow(1, "competency", "Infection Control", ""),
      sheetRow(2, "skill", "Using PPE", "", assoc = List("competency:Infection Control")))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency", "skill"))
    result.rows.flatMap(_.warnings).map(_.code) should not contain "WARN_POSSIBLE_RENAME"
  }

  it should "build a download with no Code column and link parents by name" in {
    val area = activeTerm("fw1_area_ce", "competencyarea", "communication_ethics", "Communication & Ethics")
    val comp = activeTerm("fw1_competency_pc", "competency", "patient_communication", "Patient Communication").copy(associations = List("fw1_area_ce"))
    TermSheetClassifier.buildDownloadRows(List(comp, area), Set("competencyarea", "competency")) shouldBe List(
      List("competency", "Patient Communication", "competencyarea:Communication & Ethics", ""),
      List("competencyarea", "Communication & Ethics", "", ""))
  }

  it should "build a download that links by code where a name can't stand in: shared by two terms in the level, or holding ',' or ':'" in {
    val dupA = activeTerm("fw1_competency_a", "competency", "basics", "Basics")
    val dupB = activeTerm("fw1_competency_b", "competency", "basics_2", "Basics")
    val comma = activeTerm("fw1_competency_c", "competency", "safety_quality", "Safety, Quality")
    val colon = activeTerm("fw1_competency_d", "competency", "care_part_1", "Care: Part 1")
    val skill = activeTerm("fw1_skill_s", "skill", "s", "S").copy(associations = List("fw1_competency_a", "fw1_competency_c", "fw1_competency_d"))
    val rows = TermSheetClassifier.buildDownloadRows(List(dupA, dupB, comma, colon, skill), Set("competency", "skill"))
    rows.find(_(0) == "skill").get(2) shouldBe "competency:basics,competency:safety_quality,competency:care_part_1"
  }

  it should "read a downloaded sheet as unchanged when it is uploaded again untouched" in {
    val area = activeTerm("fw1_area_ce", "competencyarea", "communication_ethics", "Communication & Ethics")
    val comp = activeTerm("fw1_competency_pc", "competency", "patient_communication", "Patient Communication").copy(associations = List("fw1_area_ce"))
    val rows = TermSheetClassifier.buildDownloadRows(List(area, comp), Set("competencyarea", "competency")).zipWithIndex.map {
      case (cols, i) => sheetRow(i, cols(0), cols(1), "", assoc = cols(2).split(",").filter(_.nonEmpty).toList, description = cols(3))
    }
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, List(area, comp), Set("competencyarea", "competency"))
    result.valid shouldBe true
    result.summary("unchanged") shouldBe 2
    result.summary("toCreate") shouldBe 0
    result.summary("toUpdate") shouldBe 0
    result.summary("toRetire") shouldBe 0
  }

  it should "link by code when the target's name is another term's code, so an untouched re-upload keeps the link" in {
    // "Alpha" got code `alpha` and was renamed "Gamma"; a new "Alpha" then got `alpha_2`.
    val gamma = activeTerm("fw1_competency_alpha", "competency", "alpha", "Gamma")
    val alpha = activeTerm("fw1_competency_alpha_2", "competency", "alpha_2", "Alpha")
    val skill = activeTerm("fw1_skill_s", "skill", "s", "S").copy(associations = List("fw1_competency_alpha_2"))
    val active = List(gamma, alpha, skill)
    val downloaded = TermSheetClassifier.buildDownloadRows(active, Set("competency", "skill"))
    downloaded.find(_(0) == "skill").get(2) shouldBe "competency:alpha_2"

    val rows = downloaded.zipWithIndex.map {
      case (cols, i) => sheetRow(i, cols(0), cols(1), "", assoc = cols(2).split(",").filter(_.nonEmpty).toList, description = cols(3))
    }
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competency", "skill"))
    result.valid shouldBe true
    result.summary("unchanged") shouldBe 3
    result.summary("toUpdate") shouldBe 0
  }

  it should "still link by name when the name is the target's own code" in {
    val alpha = activeTerm("fw1_competency_alpha", "competency", "alpha", "Alpha")
    val skill = activeTerm("fw1_skill_s", "skill", "s", "S").copy(associations = List("fw1_competency_alpha"))
    TermSheetClassifier.buildDownloadRows(List(alpha, skill), Set("competency", "skill"))
      .find(_(0) == "skill").get(2) shouldBe "competency:Alpha"
  }

  it should "flag ERR_DUPLICATE_CODE for a create row whose (Category, Code) matches a previously-retired term's key, fed in via fetchRetiredTermKeys" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    // Same mocking pattern as the fetchActiveTerms tests below -- a retired-status Term node scoped to this framework.
    val retired = termNodeWithCategory("fw1_competency_cm1", "competency", "cm1", "Old CM1", "Retired")
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(retired)))

    val retiredKeys = Await.result(TermBulkManager.fetchRetiredTermKeys("domain", "fw1", Set("competency")), 10.seconds)
    val rows = List(sheetRow(0, "competency", "Brand New Name", "cm1")) // reuses the retired code as a create
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, Nil, Set("competency"), retiredKeys)
    result.valid shouldBe false
    result.rows.head.errCode shouldBe Some("ERR_DUPLICATE_CODE")
  }

  // ===================================================================================
  // buildCommitFailureResponse -- unit-testable directly (private[managers]) since it's a pure
  // function of a hand-built ClassificationResult, same testability reasoning as classifyAndValidate.
  // ===================================================================================

  "TermSheetClassifier.buildCommitFailureResponse" should "drop the clean OK row and return only the FAILED one" in {
    val okRow = TermSheetClassifier.RowOutcome(0, "update", "competency", "cm1", "OK")
    val failedRow = TermSheetClassifier.RowOutcome(1, "create", "competency", "cm3", "FAILED", Some("ERR_DANGLING_ASSOCIATION"), Some("bad"))
    val result = TermSheetClassifier.ClassificationResult(valid = false, Map("errors" -> 1, "warnings" -> 0), Nil, Nil, Nil, List(okRow, failedRow), Nil, Nil, Nil)
    val response = TermSheetClassifier.buildCommitFailureResponse(result)
    val rows = response.getResult.get("rows").asInstanceOf[util.List[util.Map[String, AnyRef]]]
    rows.size shouldBe 1
    rows.get(0).get("status") shouldBe "FAILED"
  }

  it should "mark an already-written sibling row FAILED/ERR_COMMIT_PARTIAL_WRITE (not retired/rolled back), alongside the row that actually failed to write" in {
    val alreadyWritten = TermSheetClassifier.RowOutcome(0, "create", "competency", "cm1", "OK")
    val failed = TermSheetClassifier.RowOutcome(1, "create", "competency", "cm2", "OK")
    val result = TermSheetClassifier.ClassificationResult(valid = true, Map("errors" -> 0, "warnings" -> 0), Nil, Nil, Nil, List(alreadyWritten, failed), Nil, Nil, Nil)
    val response = TermSheetClassifier.buildCommitFailureResponse(result, Map(1 -> ("ERR_DUPLICATE_CODE", "dup")), Set(0), "ERR_COMMIT_FAILED", "aborted")
    response.getResponseCode shouldBe ResponseCode.CLIENT_ERROR
    response.getResult.get("committed") shouldBe false
    val rows = response.getResult.get("rows").asInstanceOf[util.List[util.Map[String, AnyRef]]]
    rows.get(0).get("status") shouldBe "FAILED"
    rows.get(0).get("errCode") shouldBe "ERR_COMMIT_PARTIAL_WRITE"
    rows.get(1).get("errCode") shouldBe "ERR_DUPLICATE_CODE"
    response.getResult.get("summary").asInstanceOf[util.Map[String, AnyRef]].get("errors") shouldBe 1
  }

  "TermSheetClassifier.buildCommitSuccessResponse" should "report every row's status as SUCCESS (per api-reference.md's commit-success shape), not the classify-time OK -- but only for rows carrying a warning" in {
    val updateRow = TermSheetClassifier.RowOutcome(0, "update", "competency", "cm1", "OK",
      warnings = List(TermSheetClassifier.RowIssue("WARN_ORPHAN_TERM", "orphan")))
    val createRow = TermSheetClassifier.RowOutcome(1, "create", "competency", "cm3", "OK",
      warnings = List(TermSheetClassifier.RowIssue("WARN_ORPHAN_TERM", "orphan")))
    val result = TermSheetClassifier.ClassificationResult(valid = true, Map("errors" -> 0, "warnings" -> 0), Nil, Nil, Nil,
      List(updateRow, createRow), List((sheetRow(1, "competency", "CM3", "cm3"), Nil)), Nil, Nil)
    val response = TermSheetClassifier.buildCommitSuccessResponse(result)
    val rows = response.getResult.get("rows").asInstanceOf[util.List[util.Map[String, AnyRef]]]
    rows.get(0).get("status") shouldBe "SUCCESS"
    rows.get(1).get("status") shouldBe "SUCCESS"
    rows.get(1).get("termStatus") shouldBe "Live"
  }

  it should "drop a clean unchanged row with no error and no warning entirely" in {
    val cleanRow = TermSheetClassifier.RowOutcome(0, "unchanged", "competency", "cm1", "OK")
    val result = TermSheetClassifier.ClassificationResult(valid = true, Map("errors" -> 0, "warnings" -> 0), Nil, Nil, Nil,
      List(cleanRow), Nil, Nil, Nil)
    val response = TermSheetClassifier.buildCommitSuccessResponse(result)
    val rows = response.getResult.get("rows").asInstanceOf[util.List[util.Map[String, AnyRef]]]
    rows.size shouldBe 0
  }

  // ===================================================================================
  // fetchActiveTerms / fetchAttachedCategories -- mocked GraphService
  // ===================================================================================

  "TermBulkManager.fetchActiveTerms" should "return only Term nodes scoped to this framework (identifier-prefix filter), across every requested category in one query" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val inScope = termNodeWithCategory("fw1_competency_cm1", "competency", "cm1", "CM1", "Live")
    val outOfScope = termNodeWithCategory("otherfw_competency_cm9", "competency", "cm9", "CM9", "Live", framework = "otherfw")
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(inScope, outOfScope)))

    val result = Await.result(TermBulkManager.fetchActiveTerms("domain", "fw1", Set("competency")), 10.seconds)
    result.map(_.identifier) shouldBe List("fw1_competency_cm1")
  }

  it should "leave out a term of a framework whose code starts with this framework's code" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val own = termNodeWithCategory("fw1_competency_cm1", "competency", "cm1", "CM1", "Live")
    // Framework `fw1_extra`, same category: its ids also start with "fw1_".
    val foreign = termNodeWithCategory("fw1_extra_competency_cm9", "competency", "cm9", "CM9", "Live", framework = "fw1_extra")
    val foreignRetired = termNodeWithCategory("fw1_extra_competency_cm8", "competency", "cm8", "CM8", "Retired", framework = "fw1_extra")
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(own, foreign)))
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(foreignRetired)))

    Await.result(TermBulkManager.fetchActiveTerms("domain", "fw1", Set("competency")), 10.seconds)
      .map(_.identifier) shouldBe List("fw1_competency_cm1")
    Await.result(TermBulkManager.fetchRetiredTermKeys("domain", "fw1", Set("competency")), 10.seconds) shouldBe empty
  }

  it should "keep a term whose code was edited after it was created, so its id no longer matches the code" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    // Created as cm1, then updated to code cm2: the id stays fw1_competency_cm1.
    val edited = termNodeWithCategory("fw1_competency_cm1", "competency", "cm2", "CM", "Live")
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(edited)))

    Await.result(TermBulkManager.fetchActiveTerms("domain", "fw1", Set("competency")), 10.seconds)
      .map(t => (t.identifier, t.code)) shouldBe List(("fw1_competency_cm1", "cm2"))
  }

  it should "keep a term with no link from the category instance when its id is built from this framework" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    // e.g. older data, or a child term linked only from its parent term.
    val unlinked = termNodeWithCategory("fw1_competency_cm5", "competency", "cm5", "CM5", "Live")
    unlinked.setInRelations(util.Arrays.asList(new Relation("fw1_competency_cm1", "hasSequenceMember", "fw1_competency_cm5")))
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(unlinked)))

    Await.result(TermBulkManager.fetchActiveTerms("domain", "fw1", Set("competency")), 10.seconds)
      .map(_.identifier) shouldBe List("fw1_competency_cm5")
  }

  it should "leave out a term with neither a link from this framework's category instance nor an id built from it" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    // fw1_extra's term after its code was edited: the id still starts with "fw1_", the link is fw1_extra's.
    val foreign = termNodeWithCategory("fw1_extra_competency_cm9", "competency", "cm7", "CM7", "Live", framework = "fw1_extra")
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(foreign)))

    Await.result(TermBulkManager.fetchActiveTerms("domain", "fw1", Set("competency")), 10.seconds) shouldBe empty
  }

  it should "match the category instance link regardless of case or an .img suffix" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val edited = termNodeWithCategory("fw1_competency_cm1", "competency", "cm2", "CM", "Live")
    edited.setInRelations(util.Arrays.asList(new Relation("FW1_Competency.img", "hasSequenceMember", "fw1_competency_cm1")))
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(edited)))

    Await.result(TermBulkManager.fetchActiveTerms("domain", "fw1", Set("competency")), 10.seconds)
      .map(_.identifier) shouldBe List("fw1_competency_cm1")
  }

  it should "keep a term whose stored code has uppercase or spaces, as its id is the slug of that code" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val typed = termNodeWithCategory("fw1_competency_patient-care", "competency", "Patient Care", "Patient Care", "Live")
    typed.setInRelations(new util.ArrayList[Relation]()) // checks the id match on its own
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(typed)))

    Await.result(TermBulkManager.fetchActiveTerms("domain", "fw1", Set("competency")), 10.seconds)
      .map(_.identifier) shouldBe List("fw1_competency_patient-care")
  }

  it should "return a stored name with '&' as plain text, as the sanitizer saved it" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val stored = org.sunbird.common.HtmlSanitizer.sanitizeStrict("Communication & Ethics")
    val node = termNodeWithCategory("fw1_competencyarea_ce", "competencyarea", "ce", stored, "Live")
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(node)))

    val result = Await.result(TermBulkManager.fetchActiveTerms("domain", "fw1", Set("competencyarea")), 10.seconds)
    result.map(_.name) shouldBe List("Communication & Ethics")
  }

  it should "count a re-uploaded row with '&', quotes and '+' in its name as unchanged" in {
    val name = "Communication & Ethics: Tom's \"C++\""
    val description = "Talk & listen"
    val sanitize = org.sunbird.common.HtmlSanitizer.sanitizeStrict _
    val active = List(TermSheetClassifier.ActiveTerm("fw1_competencyarea_ce", "competencyarea", "ce",
      sanitize(name), sanitize(description), "Live"))
    val rows = List(sheetRow(0, "competencyarea", name, "", description = description))
    val result = TermSheetClassifier.classifyAndValidate("fw1", rows, active, Set("competencyarea"))
    result.summary("unchanged") shouldBe 1
    result.summary("toUpdate") shouldBe 0
    result.summary("toCreate") shouldBe 0
    result.summary("toRetire") shouldBe 0
  }

  it should "make no query and return an empty list when no categories are given" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    // graphDB.getNodeByUniqueIds is intentionally left un-stubbed: this must short-circuit without a query.
    val result = Await.result(TermBulkManager.fetchActiveTerms("domain", "fw1", Set.empty), 10.seconds)
    result shouldBe empty
  }

  "TermBulkManager.fetchAttachedCategories" should "resolve the framework's attached CategoryInstance codes via its live-edit node's hasSequenceMember relations" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Draft", List("cat_competency"))
    val catNode = categoryInstanceNodeWithCode("cat_competency", "competency")
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(catNode)))
    val result = Await.result(TermBulkManager.fetchAttachedCategories("domain", "fw1"), 10.seconds)
    result shouldBe Set("competency")
  }

  it should "preserve a CategoryInstance code's original case (never lowercase it), so downloadTerms' dropdown matches the Category cells it renders" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Draft", List("cat_Competency"))
    val catNode = categoryInstanceNodeWithCode("cat_Competency", "Competency")
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(catNode)))
    val result = Await.result(TermBulkManager.fetchAttachedCategories("domain", "fw1"), 10.seconds)
    result shouldBe Set("Competency")
  }

  it should "return an empty set (never a query) when the framework has no attached categories" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Draft", Nil)
    // graphDB.getNodeByUniqueIds is intentionally left un-stubbed: no categories means no query needed.
    val result = Await.result(TermBulkManager.fetchAttachedCategories("domain", "fw1"), 10.seconds)
    result shouldBe empty
  }

  // ===================================================================================
  // bulkValidateTerm / bulkCommitTerm / downloadTerms -- mocked orchestration
  // ===================================================================================

  private def routeSearchCriteria(criteria: SearchCriteria): String = {
    val filters = Option(criteria.getMetadata).map(_.asScala.flatMap(mc => Option(mc.getFilters).map(_.asScala).getOrElse(Nil))).getOrElse(Nil)
    if (filters.exists(_.getProperty == SystemProperties.IL_UNIQUE_ID.name())) "categoryCodes"
    else if (filters.exists(f => f.getProperty == "status" && f.getOperator == SearchConditions.OP_EQUAL)) "pendingReview"
    else "activeTerms"
  }

  private def stubGetNodeByUniqueIds(graphDB: GraphService, categoryInstances: util.List[Node] = new util.ArrayList[Node](),
                                      pendingReview: util.List[Node] = new util.ArrayList[Node](),
                                      activeTerms: util.List[Node] = new util.ArrayList[Node]()): Unit = {
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).onCall((_: String, criteria: SearchCriteria) =>
      routeSearchCriteria(criteria) match {
        case "categoryCodes" => Future(categoryInstances)
        case "pendingReview" => Future(pendingReview)
        case _ => Future(activeTerms)
      }
    ).anyNumberOfTimes()
  }

  private def frameworkNodeWithCategories(identifier: String, status: String, categoryInstanceIds: List[String]): Node = {
    val node = new Node()
    node.setIdentifier(identifier)
    node.setObjectType("Framework")
    node.setMetadata(new util.HashMap[String, AnyRef]() { { put("status", status) } })
    val rels = categoryInstanceIds.map { id =>
      val r = new Relation(identifier, "hasSequenceMember", id)
      r.setStartNodeObjectType("Framework")
      r.setEndNodeObjectType("CategoryInstance")
      r
    }
    node.setOutRelations(rels.asJava)
    node
  }

  private def stubFrameworkNode(graphDB: GraphService, status: String, categoryInstanceIds: List[String]): Unit = {
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "fw1.img", *, *).returns(notFoundFailure()).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "fw1", *, *).returns(Future(frameworkNodeWithCategories("fw1", status, categoryInstanceIds))).anyNumberOfTimes()
  }

  private def categoryInstanceNodeWithCode(identifier: String, code: String): Node = {
    val node = new Node()
    node.setIdentifier(identifier)
    node.setObjectType("CategoryInstance")
    node.setMetadata(new util.HashMap[String, AnyRef]() { { put("code", code) } })
    node
  }

  // Linked from its framework's category instance, as TermActor and bulk create link every term.
  private def termNodeWithCategory(identifier: String, category: String, code: String, name: String, status: String,
                                   framework: String = "fw1"): Node = {
    val node = new Node()
    node.setIdentifier(identifier)
    node.setObjectType("Term")
    node.setMetadata(new util.HashMap[String, AnyRef]() {
      {
        put("category", category); put("code", code); put("name", name); put("status", status); put("description", "")
      }
    })
    node.setInRelations(util.Arrays.asList(new Relation(TaxonomyUtil.generateIdentifier(framework, category), "hasSequenceMember", identifier)))
    node
  }

  private def notFoundFailure(): Future[Node] = Future.failed(new CompletionException(new ResourceNotFoundException("ERR_NODE_NOT_FOUND", "not found")))

  private def buildCsvFile(rows: List[List[String]]): (File, String) = {
    val file = File.createTempFile("bulkterms", ".csv")
    file.deleteOnExit()
    val fos = new FileOutputStream(file)
    val out = new OutputStreamWriter(fos, StandardCharsets.UTF_8)
    var printer: CSVPrinter = null
    try {
      printer = new CSVPrinter(out, CSVFormat.DEFAULT)
      printer.printRecord(TermSheetReader.HEADERS.asJava)
      rows.foreach(values => printer.printRecord(values.asJava))
    } finally {
      if (printer != null) printer.close() else out.close()
    }
    (file, "terms.csv")
  }

  private def bulkFileRequest(frameworkId: String, file: File, fileName: String): Request = {
    val request = new Request()
    // Needs the same objectType/schemaName/version context() carries elsewhere in this file --
    // without it, DataNode.create's schema lookup NPEs the moment phase-1 create actually runs
    // (the real controller flow sets this via setRequestContext before dispatch).
    request.setContext(context())
    request.setObjectType("Term")
    request.put("framework", frameworkId)
    request.put("file", file)
    request.put("fileName", fileName)
    request
  }

  "TermBulkManager.bulkValidateTerm" should "reject with ERR_FRAMEWORK_REVIEW_IN_PROGRESS before ever parsing the file, when the framework is under Review" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Review", Nil)
    val (file, name) = buildCsvFile(Nil)
    val thrown = intercept[ClientException] {
      Await.result(TermBulkManager.bulkValidateTerm(bulkFileRequest("fw1", file, name)), 10.seconds)
    }
    thrown.getErrCode shouldBe "ERR_FRAMEWORK_REVIEW_IN_PROGRESS"
  }

  it should "also block while the framework is Processing" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Processing", Nil)
    val (file, name) = buildCsvFile(Nil)
    val thrown = intercept[ClientException] {
      Await.result(TermBulkManager.bulkValidateTerm(bulkFileRequest("fw1", file, name)), 10.seconds)
    }
    thrown.getErrCode shouldBe "ERR_FRAMEWORK_REVIEW_IN_PROGRESS"
  }

  it should "return OK/valid=true for a clean sheet" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Draft", List("cat_competency"))
    val catNode = categoryInstanceNodeWithCode("cat_competency", "competency")
    stubGetNodeByUniqueIds(graphDB, categoryInstances = util.Arrays.asList(catNode))
    val (file, name) = buildCsvFile(List(List("competency", "CM1", "cm1", "", "")))
    val response = Await.result(TermBulkManager.bulkValidateTerm(bulkFileRequest("fw1", file, name)), 10.seconds)
    response.getResponseCode shouldBe ResponseCode.OK
    response.getResult.get("valid") shouldBe true
    file.exists() shouldBe false // the uploaded temp file must not leak past this call
  }

  it should "return CLIENT_ERROR/valid=false for a dirty sheet (unknown category), and still clean up the temp file" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Draft", List("cat_competency"))
    val catNode = categoryInstanceNodeWithCode("cat_competency", "competency")
    stubGetNodeByUniqueIds(graphDB, categoryInstances = util.Arrays.asList(catNode))
    val (file, name) = buildCsvFile(List(List("unknown-category", "X", "x1", "", "")))
    val response = Await.result(TermBulkManager.bulkValidateTerm(bulkFileRequest("fw1", file, name)), 10.seconds)
    response.getResponseCode shouldBe ResponseCode.CLIENT_ERROR
    response.getResult.get("valid") shouldBe false
    file.exists() shouldBe false
  }

  "TermBulkManager.bulkCommitTerm" should "abort with zero writes when the sheet has even one bad row (all-or-nothing)" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Draft", List("cat_competency"))
    val catNode = categoryInstanceNodeWithCode("cat_competency", "competency")
    stubGetNodeByUniqueIds(graphDB, categoryInstances = util.Arrays.asList(catNode))
    // graphDB.addNode/upsertNode/updateNodes are intentionally left un-stubbed: ScalaMock fails the test if any is called.
    val (file, name) = buildCsvFile(List(List("competency", "CM1", "cm1", "skill:doesnotexist", "")))
    val response = Await.result(TermBulkManager.bulkCommitTerm(bulkFileRequest("fw1", file, name)), 10.seconds)
    response.getResponseCode shouldBe ResponseCode.CLIENT_ERROR
    response.getResult.get("committed") shouldBe false
  }

  it should "NOT compensate (retire) sibling create rows that already wrote -- leave cm1 live, skip phase 2/3 entirely, and report committed:false when one row hits a write-time-only unique-constraint collision classifyAndValidate couldn't have seen" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Draft", List("cat_competency"))
    val catNode = categoryInstanceNodeWithCode("cat_competency", "competency")
    stubGetNodeByUniqueIds(graphDB, categoryInstances = util.Arrays.asList(catNode))
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "cat_competency", *, *).returns(Future(catNode)).anyNumberOfTimes()
    // commitClassification's phase-1 create resolves the category instance a second way --
    // validateCategoryInstance looks it up by its OWN deterministic id (frameworkId_category),
    // distinct from the "cat_competency" id fetchAttachedCategories's relation-based lookup uses.
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "fw1_competency", *, *).returns(Future(categoryInstanceNodeWithCode("fw1_competency", "competency"))).anyNumberOfTimes()

    (graphDB.checkCyclicLoop _).expects(*, *, *, *).returns(noLoop()).anyNumberOfTimes()
    (graphDB.createRelation(_: String, _: java.util.List[java.util.Map[String, AnyRef]])).expects(*, *).returns(Future(new Response())).anyNumberOfTimes()
    // cm1 writes fine; cm2 hits the unique-index collision only the actual write can catch
    // (classifyAndValidate has no way to see this ahead of time -- that's the whole point).
    (graphDB.addNode(_: String, _: Node)).expects(*, *).onCall((_: String, n: Node) => n.getIdentifier match {
      case "fw1_competency_cm1" => Future(termNode("fw1_competency_cm1", "cm1"))
      case "fw1_competency_cm2" => Future.failed(new ClientException(DACErrorCodeConstants.CONSTRAINT_VALIDATION_FAILED.name(), "Node with this identifier already exists"))
      case other => Future.failed(new ClientException("ERR_UNEXPECTED_ADD_NODE_CALL", s"unexpected addNode call for $other"))
    }).anyNumberOfTimes()
    // graphDB.updateNodes/upsertNode are intentionally left un-stubbed: ScalaMock fails the test if
    // either is called -- cm1 must NOT be retired (that would permanently burn its code, per §4.7's
    // permanent-code-uniqueness rule, purely as a side effect of cm2's unrelated write-time failure),
    // and phase 2/3 must never run once phase 1 has any failure.

    val (file, name) = buildCsvFile(List(
      List("competency", "CM1", "cm1", "", ""),
      List("competency", "CM2", "cm2", "", "")
    ))
    val response = Await.result(TermBulkManager.bulkCommitTerm(bulkFileRequest("fw1", file, name)), 10.seconds)
    response.getResponseCode shouldBe ResponseCode.CLIENT_ERROR
    response.getResult.get("committed") shouldBe false

    val rows = response.getResult.get("rows").asInstanceOf[util.List[util.Map[String, AnyRef]]]
    rows.size shouldBe 2
    val byCode = rows.asScala.map(r => r.get("code") -> r).toMap
    // cm1 already exists (write succeeded) and is left exactly as-is -- flagged, not retired.
    byCode("cm1").get("errCode") shouldBe "ERR_COMMIT_PARTIAL_WRITE"
    byCode("cm2").get("errCode") shouldBe "ERR_DUPLICATE_CODE"
  }

  it should "commit a mixed create+update+retire sheet in order: create (status=Live) -> associate -> retire-by-omission" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Draft", List("cat_competency"))

    val catNode = categoryInstanceNodeWithCode("cat_competency", "competency")
    val existingUpdate = termNodeWithCategory("fw1_competency_cm1", "competency", "cm1", "Old CM1", "Live")
    val existingRetire = termNodeWithCategory("fw1_competency_cm2", "competency", "cm2", "CM2", "Live")
    stubGetNodeByUniqueIds(graphDB, categoryInstances = util.Arrays.asList(catNode), activeTerms = util.Arrays.asList(existingUpdate, existingRetire))

    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "cat_competency", *, *).returns(Future(catNode)).anyNumberOfTimes()
    // See the sibling "compensate" test above: validateCategoryInstance resolves the category
    // instance by its own deterministic id (frameworkId_category), not the "cat_competency" id
    // fetchAttachedCategories's relation-based lookup uses.
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "fw1_competency", *, *).returns(Future(categoryInstanceNodeWithCode("fw1_competency", "competency"))).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "fw1_competency_cm1", *, *).returns(Future(existingUpdate)).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "fw1_competency_cm3", *, *).returns(Future(termNode("fw1_competency_cm3", "cm3"))).anyNumberOfTimes()

    val order = mutable.ListBuffer.empty[String]
    (graphDB.checkCyclicLoop _).expects(*, *, *, *).returns(noLoop()).anyNumberOfTimes()
    (graphDB.addNode(_: String, _: Node)).expects(*, *).onCall((_: String, n: Node) => {
      order += "create"
      Future(termNode(n.getIdentifier, n.getIdentifier.split("_").last))
    }).anyNumberOfTimes()
    (graphDB.createRelation(_: String, _: java.util.List[java.util.Map[String, AnyRef]])).expects(*, *).returns(Future(new Response())).anyNumberOfTimes()
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).onCall((_: String, n: Node, _: Request) => {
      order += "associate"
      Future(n)
    }).anyNumberOfTimes()
    (graphDB.updateNodes(_: String, _: java.util.List[String], _: java.util.Map[String, AnyRef])).expects(*, *, *).onCall((_: String, ids: java.util.List[String], metadata: java.util.Map[String, AnyRef]) => {
      order += "retire"
      assert(ids.asScala.contains("fw1_competency_cm2"))
      assert("Retired".equals(metadata.get("status")))
      Future(new util.HashMap[String, Node]())
    })

    val (file, name) = buildCsvFile(List(
      List("competency", "New CM1", "cm1", "", "updated"), // update cm1
      List("competency", "CM3", "cm3", "", "") // create cm3
      // cm2 omitted -> retire by omission
    ))
    val response = Await.result(TermBulkManager.bulkCommitTerm(bulkFileRequest("fw1", file, name)), 10.seconds)
    response.getResponseCode shouldBe ResponseCode.OK
    response.getResult.get("committed") shouldBe true
    val summary = response.getResult.get("summary").asInstanceOf[util.Map[String, AnyRef]]
    summary.get("created") shouldBe 1
    summary.get("updated") shouldBe 1
    summary.get("retired") shouldBe 1
    val rows = response.getResult.get("rows").asInstanceOf[util.List[util.Map[String, AnyRef]]]
    // Both rows change something (cm1 is renamed, cm3 is new), so both are listed; cm3 also carries WARN_ORPHAN_TERM.
    rows.size shouldBe 2
    rows.asScala.map(_.get("code")).toSet shouldBe Set("cm1", "cm3")
    rows.asScala.find(_.get("code") == "cm3").get.get("warnings") should not be null
    // Phase ordering: every "create" precedes every "associate" (2 -- one for the fresh cm3, one
    // for cm1's own metadata/association patch), which precede the single "retire" bulkUpdate.
    order.count(_ == "create") shouldBe 1
    order.count(_ == "associate") shouldBe 2
    order.count(_ == "retire") shouldBe 1
    order.indexOf("create") should be < order.indexOf("associate")
    order.lastIndexOf("associate") should be < order.indexOf("retire")
  }

  it should "add the missing category link when re-committing a term whose link failed to save" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Draft", List("cat_competency"))
    val catNode = categoryInstanceNodeWithCode("cat_competency", "competency")
    // Created, but its link from fw1_competency was never saved: found by its id only.
    val orphan = termNodeWithCategory("fw1_competency_cm1", "competency", "cm1", "CM1", "Live")
    orphan.setInRelations(new util.ArrayList[Relation]())
    stubGetNodeByUniqueIds(graphDB, categoryInstances = util.Arrays.asList(catNode), activeTerms = util.Arrays.asList(orphan))
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "cat_competency", *, *).returns(Future(catNode)).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "fw1_competency_cm1", *, *).returns(Future(termNode("fw1_competency_cm1", "cm1"))).anyNumberOfTimes()
    // The category instance already holds three terms, at positions 1-3.
    val fwCategory = categoryInstanceNodeWithCode("fw1_competency", "competency")
    fwCategory.setOutRelations(util.Arrays.asList((1 to 3).map { i =>
      val r = new Relation("fw1_competency", "hasSequenceMember", s"fw1_competency_m$i")
      r.setMetadata(new util.HashMap[String, Object]() { { put("IL_SEQUENCE_INDEX", Integer.valueOf(i)) } }); r
    }: _*))
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "fw1_competency", *, *).returns(Future(fwCategory)).anyNumberOfTimes()
    (graphDB.checkCyclicLoop _).expects(*, *, *, *).returns(noLoop()).anyNumberOfTimes()
    val written = mutable.ListBuffer.empty[Node]
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).onCall((_: String, n: Node, _: Request) => { written += n; Future(n) }).anyNumberOfTimes()
    (graphDB.createRelation(_: String, _: java.util.List[java.util.Map[String, AnyRef]])).expects(*, *).returns(Future(new Response())).anyNumberOfTimes()
    (graphDB.removeRelation(_: String, _: java.util.List[java.util.Map[String, AnyRef]])).expects(*, *).returns(Future(new Response())).anyNumberOfTimes()

    val (file, name) = buildCsvFile(List(List("competency", "CM1", "cm1", "", "")))
    val response = Await.result(TermBulkManager.bulkCommitTerm(bulkFileRequest("fw1", file, name)), 10.seconds)
    response.getResponseCode shouldBe ResponseCode.OK
    response.getResult.get("summary").asInstanceOf[util.Map[String, AnyRef]].get("updated") shouldBe 1
    val added = written.flatMap(n => Option(n.getAddedRelations).map(_.asScala).getOrElse(Nil))
    val restored = added.find(r => r.getStartNodeId == "fw1_competency" && r.getEndNodeId == "fw1_competency_cm1")
    restored should not be empty
    // Placed after the category's current members, like a create, not at the front.
    restored.get.getMetadata.get("IL_SEQUENCE_INDEX") shouldBe 4
  }

  it should "mark only a term with no sequence link at all as unlinked, not a child linked from its parent" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    // A child in a hierarchy, linked only from its parent term: must not get a category link of its own.
    val child = termNodeWithCategory("fw1_competency_cm5", "competency", "cm5", "CM5", "Live")
    child.setInRelations(util.Arrays.asList(new Relation("fw1_competency_cm1", "hasSequenceMember", "fw1_competency_cm5")))
    val orphan = termNodeWithCategory("fw1_competency_cm6", "competency", "cm6", "CM6", "Live")
    orphan.setInRelations(new util.ArrayList[Relation]())
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(util.Arrays.asList(child, orphan)))

    Await.result(TermBulkManager.fetchActiveTerms("domain", "fw1", Set("competency")), 10.seconds)
      .map(t => t.identifier -> t.unlinked) shouldBe List("fw1_competency_cm5" -> false, "fw1_competency_cm6" -> true)
  }

  it should "store a created term under the framework's spelling of its category, not the sheet's" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Draft", List("cat_competency"))

    val catNode = categoryInstanceNodeWithCode("cat_competency", "competency")
    stubGetNodeByUniqueIds(graphDB, categoryInstances = util.Arrays.asList(catNode))
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "cat_competency", *, *).returns(Future(catNode)).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "fw1_competency", *, *).returns(Future(categoryInstanceNodeWithCode("fw1_competency", "competency"))).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).onCall((_: String, id: String, _: Boolean, _: Request) => Future(termNode(id, id.split("_").last))).anyNumberOfTimes()

    val storedCategories = mutable.ListBuffer.empty[AnyRef]
    (graphDB.checkCyclicLoop _).expects(*, *, *, *).returns(noLoop()).anyNumberOfTimes()
    (graphDB.addNode(_: String, _: Node)).expects(*, *).onCall((_: String, n: Node) => {
      storedCategories += n.getMetadata.get("category")
      Future(termNode(n.getIdentifier, n.getIdentifier.split("_").last))
    }).anyNumberOfTimes()
    (graphDB.createRelation(_: String, _: java.util.List[java.util.Map[String, AnyRef]])).expects(*, *).returns(Future(new Response())).anyNumberOfTimes()
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).onCall((_: String, n: Node, _: Request) => Future(n)).anyNumberOfTimes()

    val (file, name) = buildCsvFile(List(
      List("Competency", "CM3", "cm3", "", ""),
      List("COMPETENCY", "CM4", "cm4", "", "")
    ))
    val response = Await.result(TermBulkManager.bulkCommitTerm(bulkFileRequest("fw1", file, name)), 10.seconds)
    response.getResponseCode shouldBe ResponseCode.OK
    response.getResult.get("committed") shouldBe true
    storedCategories.toList shouldBe List("competency", "competency")
  }

  it should "resolve a sheet category to the framework's spelling, or keep it when it isn't attached" in {
    TermBulkManager.canonicalCategory(Set("competency", "gradeLevel"), " GradeLevel ") shouldBe "gradeLevel"
    TermBulkManager.canonicalCategory(Set("competency"), "Competency") shouldBe "competency"
    TermBulkManager.canonicalCategory(Set("competency"), "skill") shouldBe "skill"
  }

  it should "surface an update-row write failure during the associate phase, aborting before retire ever runs" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    stubFrameworkNode(graphDB, "Draft", List("cat_competency"))

    val catNode = categoryInstanceNodeWithCode("cat_competency", "competency")
    val existingUpdate = termNodeWithCategory("fw1_competency_cm1", "competency", "cm1", "Old CM1", "Live")
    val existingRetire = termNodeWithCategory("fw1_competency_cm2", "competency", "cm2", "CM2", "Live")
    stubGetNodeByUniqueIds(graphDB, categoryInstances = util.Arrays.asList(catNode), activeTerms = util.Arrays.asList(existingUpdate, existingRetire))

    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "cat_competency", *, *).returns(Future(catNode)).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "fw1_competency", *, *).returns(Future(categoryInstanceNodeWithCode("fw1_competency", "competency"))).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "fw1_competency_cm1", *, *)
      .returns(Future.failed(new CompletionException(new ResourceNotFoundException("ERR_TERM_NOT_FOUND", "Term not found"))))
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, "fw1_competency_cm3", *, *).returns(Future(termNode("fw1_competency_cm3", "cm3"))).anyNumberOfTimes()

    (graphDB.checkCyclicLoop _).expects(*, *, *, *).returns(noLoop()).anyNumberOfTimes()
    (graphDB.addNode(_: String, _: Node)).expects(*, *).onCall((_: String, n: Node) => Future(termNode(n.getIdentifier, n.getIdentifier.split("_").last))).anyNumberOfTimes()
    (graphDB.createRelation(_: String, _: java.util.List[java.util.Map[String, AnyRef]])).expects(*, *).returns(Future(new Response())).anyNumberOfTimes()
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).onCall((_: String, n: Node, _: Request) => Future(n)).anyNumberOfTimes()

    val (file, name) = buildCsvFile(List(
      List("competency", "New CM1", "cm1", "", "updated"), 
      List("competency", "CM3", "cm3", "", "") 
    ))
    val response = Await.result(TermBulkManager.bulkCommitTerm(bulkFileRequest("fw1", file, name)), 10.seconds)
    response.getResponseCode shouldBe ResponseCode.CLIENT_ERROR
    response.getResult.get("committed") shouldBe false
    response.getParams.getErr shouldBe "ERR_ASSOCIATE_FAILED"

    val rows = response.getResult.get("rows").asInstanceOf[util.List[util.Map[String, AnyRef]]]
    val byCode = rows.asScala.map(r => r.get("code") -> r).toMap
    byCode("cm1").get("errCode") shouldBe "RESOURCE_NOT_FOUND"
  }

  "TermBulkManager.downloadTerms" should "upload a .csv file with the header row and one row per active term when the framework already has terms" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    implicit val ss: StorageService = mock[StorageService]

    stubFrameworkNode(graphDB, "Live", List("cat_competency"))
    val catNode = categoryInstanceNodeWithCode("cat_competency", "competency")
    val term1 = termNodeWithCategory("fw1_competency_cm1", "competency", "cm1", "CM1", "Live")
    stubGetNodeByUniqueIds(graphDB, categoryInstances = util.Arrays.asList(catNode), activeTerms = util.Arrays.asList(term1))

    // Production code deletes the temp csv in a `finally` right after uploadFile returns (so a
    // real upload never leaks a file), so the file must be inspected INSIDE this mocked call,
    // while it still exists on disk -- not after Await.result returns below.
    var records: List[CSVRecord] = null
    (ss.uploadFile(_: String, _: File, _: Option[Boolean])).expects(*, *, *).onCall((_: String, f: File, _: Option[Boolean]) => {
      val parser = CSVParser.parse(f, StandardCharsets.UTF_8, CSVFormat.DEFAULT)
      try records = parser.getRecords.asScala.toList finally parser.close()
      Array[String]("competencyframework/csv/terms.csv", "https://cdn.example.com/competencyframework/csv/terms.csv")
    })

    val request = new Request()
    request.setContext(new util.HashMap[String, AnyRef]() { { put("graph_id", "domain") } })
    request.put("framework", "fw1")

    val response = Await.result(TermBulkManager.downloadTerms(request), 10.seconds)
    response.getResult.get("fileUrl") shouldBe "https://cdn.example.com/competencyframework/csv/terms.csv"
    response.getResult.get("ttl") shouldBe "86400"

    records.head.asScala.toList shouldBe TermSheetReader.REQUIRED_HEADERS
    records(1).asScala.toList shouldBe List("competency", "CM1", "", "")
  }

  it should "upload a .csv with one placeholder row per attached category (Category filled in, everything else blank) when the framework has zero terms" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    implicit val ss: StorageService = mock[StorageService]

    stubFrameworkNode(graphDB, "Live", List("cat_competency", "cat_skill"))
    val catCompetency = categoryInstanceNodeWithCode("cat_competency", "competency")
    val catSkill = categoryInstanceNodeWithCode("cat_skill", "skill")
    // activeTerms is intentionally left at its default (empty) -- this is the empty-framework case.
    stubGetNodeByUniqueIds(graphDB, categoryInstances = util.Arrays.asList(catCompetency, catSkill))

    var records: List[CSVRecord] = null
    (ss.uploadFile(_: String, _: File, _: Option[Boolean])).expects(*, *, *).onCall((_: String, f: File, _: Option[Boolean]) => {
      val parser = CSVParser.parse(f, StandardCharsets.UTF_8, CSVFormat.DEFAULT)
      try records = parser.getRecords.asScala.toList finally parser.close()
      Array[String]("competencyframework/csv/terms.csv", "https://cdn.example.com/competencyframework/csv/terms.csv")
    })

    val request = new Request()
    request.setContext(new util.HashMap[String, AnyRef]() { { put("graph_id", "domain") } })
    request.put("framework", "fw1")

    Await.result(TermBulkManager.downloadTerms(request), 10.seconds)

    records.head.asScala.toList shouldBe TermSheetReader.REQUIRED_HEADERS
    records.tail.map(_.asScala.toList) shouldBe List(
      List("competency", "", "", ""),
      List("skill", "", "", "")
    )
  }
}
