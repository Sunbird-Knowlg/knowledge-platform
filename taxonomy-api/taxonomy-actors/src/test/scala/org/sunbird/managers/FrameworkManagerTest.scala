package org.sunbird.managers

import org.scalatest.{FlatSpec, Matchers}
import org.scalamock.scalatest.MockFactory
import org.sunbird.common.dto.Request
import org.sunbird.common.exception.ClientException
import org.sunbird.graph.{GraphService, OntologyEngineContext}
import org.sunbird.graph.dac.model.{Node, Relation, SearchCriteria, SubGraph}
import org.sunbird.utils.Constants

import java.util
import org.sunbird.mangers.FrameworkManager
import org.sunbird.mangers.FrameworkManager._

import scala.collection.convert.ImplicitConversions._
import scala.concurrent.duration._
import scala.concurrent.ExecutionContext
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.{Await, Future}


class FrameworkManagerTest extends FlatSpec with Matchers with MockFactory{

  "FrameworkManager" should "correctly filter framework categories and remove associations" in {
    val framework = new util.HashMap[String, AnyRef]()
    framework.put("name", "framework_test")
    framework.put("code", "framework_test")
    framework.put("description", "desc_test")
    framework.put("channel", "channel_test")
    framework.put("languageCode", new util.ArrayList[String]())
    framework.put("systemDefault", "No")
    framework.put("objectType", "Framework")
    framework.put("status", "Live")
    framework.put("categories", new util.ArrayList[util.Map[String, AnyRef]]())
    framework.put("owner", "in.ekstep")
    framework.put("type", "K-12")

    val category1 = new util.HashMap[String, AnyRef]()
    category1.put("name", "Subject")
    category1.put("code", "subject")
    val category2 = new util.HashMap[String, AnyRef]()
    category2.put("name", "Grade")
    category2.put("code", "grade")
    val categories = new util.ArrayList[util.Map[String, AnyRef]]()
    categories.add(category1)
    categories.add(category2)


    val categoryNames = new util.ArrayList[String]()
    categoryNames.add("subject")
    

    val term1 = new util.HashMap[String, AnyRef]()
    term1.put("name", "Term1")
    term1.put("code", "term1")
    val associations1 = new util.ArrayList[util.Map[String, AnyRef]]()
    val association1 = new util.HashMap[String, AnyRef]()
    association1.put("category", "Category1")
    associations1.add(association1)
    term1.put("associations", associations1)

    val term2 = new util.HashMap[String, AnyRef]()
    term2.put("name", "Term2")
    term2.put("code", "term2")
    val associations2 = new util.ArrayList[util.Map[String, AnyRef]]()
    val association2 = new util.HashMap[String, AnyRef]()
    association2.put("category", "Category2")
    associations2.add(association2)
    term2.put("associations", associations2)

    category1.put("terms", new util.ArrayList[util.Map[String, AnyRef]]())
    category1.get("terms").asInstanceOf[util.List[util.Map[String, AnyRef]]].add(term1)
    category1.get("terms").asInstanceOf[util.List[util.Map[String, AnyRef]]].add(term2)

    val returnCategories = new util.ArrayList[String]()
    returnCategories.add("Category1")
    returnCategories.add("Category2")

    framework.put("categories", categories)

    val frameworkWithAssociationsRemoved = filterFrameworkCategories(framework, categoryNames)
    val filteredTerms = frameworkWithAssociationsRemoved
      .getOrElse("categories", new util.ArrayList[util.Map[String, AnyRef]]())
      .asInstanceOf[util.List[util.Map[String, AnyRef]]]
      .flatMap(_.getOrDefault("terms", new util.ArrayList[util.Map[String, AnyRef]]).asInstanceOf[util.List[util.Map[String, AnyRef]]])

    assert(filteredTerms.contains(term1))
    assert(filteredTerms.contains(term2))
    assert(!term1.containsKey("associations"))
    assert(!term2.containsKey("associations"))
  }

  "FrameworkManager.reviewFramework" should "fail when the framework hierarchy is empty" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val err = the[ClientException] thrownBy FrameworkManager.reviewFramework("fw1", getReviewRequest(), new util.HashMap[String, AnyRef]())
    assert("ERR_FRAMEWORK_NOT_FOUND".equals(err.getErrCode))
  }

  it should "fail when the framework is under processing" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val hierarchy = getFrameworkHierarchy("Processing", List(getCategory("Subject", 1)))
    val err = the[ClientException] thrownBy FrameworkManager.reviewFramework("fw1", getReviewRequest(), hierarchy)
    assert("ERR_NODE_ACCESS_DENIED".equals(err.getErrCode))
  }

  it should "fail when the framework has no categories" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val hierarchy = getFrameworkHierarchy("Draft", Nil)
    val err = the[ClientException] thrownBy FrameworkManager.reviewFramework("fw1", getReviewRequest(), hierarchy)
    assert("ERR_INVALID_FRAMEWORK".equals(err.getErrCode))
  }

  it should "fail when a category has no terms" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val hierarchy = getFrameworkHierarchy("Draft", List(getCategory("Subject", 1), getCategory("Grade", 0)))
    val err = the[ClientException] thrownBy FrameworkManager.reviewFramework("fw1", getReviewRequest(), hierarchy)
    assert("ERR_INVALID_CATEGORY".equals(err.getErrCode))
    assert(err.getMessage.contains("Grade"))
  }

  it should "set status to Review and update the framework when every category has terms" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val node = new Node("domain", "DATA_NODE", "Framework")
    node.setIdentifier("fw1")
    node.setObjectType("Framework")
    node.setMetadata(new util.HashMap[String, AnyRef]() {
      {
        put("identifier", "fw1")
        put("objectType", "Framework")
        put("name", "fw1")
        put("code", "fw1")
        put("type", "K-12")
        put("status", "Draft")
        put("versionKey", "1234")
      }
    })
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node)).anyNumberOfTimes()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(new util.ArrayList[Node]())).anyNumberOfTimes()
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).returns(Future(node))

    val request = getReviewRequest()
    val hierarchy = getFrameworkHierarchy("Draft", List(getCategory("Subject", 2)))
    val response = Await.result(FrameworkManager.reviewFramework("fw1", request, hierarchy), 10.seconds)
    assert("fw1".equals(response.getResult.get("identifier")))
    assert("Review".equals(request.getRequest.get(Constants.STATUS)))
  }

  private def getFrameworkHierarchy(status: String, categories: List[util.Map[String, AnyRef]]): util.Map[String, AnyRef] = {
    val hierarchy = new util.HashMap[String, AnyRef]()
    hierarchy.put("identifier", "fw1")
    hierarchy.put("objectType", "Framework")
    hierarchy.put("status", status)
    val categoryList = new util.ArrayList[util.Map[String, AnyRef]]()
    categories.foreach(category => categoryList.add(category))
    hierarchy.put("categories", categoryList)
    hierarchy
  }

  private def getCategory(name: String, termCount: Int): util.Map[String, AnyRef] = {
    val terms = new util.ArrayList[util.Map[String, AnyRef]]()
    (1 to termCount).foreach { i =>
      val term = new util.HashMap[String, AnyRef]()
      term.put("name", s"$name term $i")
      terms.add(term)
    }
    val category = new util.HashMap[String, AnyRef]()
    category.put("name", name)
    category.put("code", name.toLowerCase)
    category.put("terms", terms)
    category
  }

  private def getReviewRequest(): Request = {
    val request = new Request()
    request.setContext(new util.HashMap[String, AnyRef]() {
      {
        put("graph_id", "domain")
        put("version", "1.0")
        put("objectType", "Framework")
        put("schemaName", "framework")
        put("identifier", "fw1")
      }
    })
    request
  }


  }