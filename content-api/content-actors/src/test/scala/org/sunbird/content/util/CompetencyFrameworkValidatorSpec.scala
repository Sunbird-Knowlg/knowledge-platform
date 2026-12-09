package org.sunbird.content.util

import java.util

import org.scalamock.scalatest.MockFactory
import org.scalatest.{FlatSpec, Matchers}
import org.sunbird.common.dto.{Request, Response, ResponseHandler}
import org.sunbird.common.exception.ClientException
import org.sunbird.graph.dac.model.{Node, SearchCriteria}
import org.sunbird.graph.utils.ScalaJsonUtils
import org.sunbird.graph.{GraphService, OntologyEngineContext}

import scala.collection.JavaConverters._
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

class CompetencyFrameworkValidatorSpec extends FlatSpec with Matchers with MockFactory {

  implicit val ec: ExecutionContext = ExecutionContext.global

  "CompetencyFrameworkValidator" should "skip validation for non Competency Framework content" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val node = getNode("do_plain", "Digital Textbook")
    Await.result(CompetencyFrameworkValidator.validateCompetencyFramework(getRequest(), node), 10.seconds)
  }

  it should "pass for a valid Competency Framework hierarchy" in {
    validate(getFramework())
  }

  it should "fail when sector name is empty" in {
    val err = intercept[ClientException] {
      validate(getFramework("sector" -> Map("name" -> "", "domain" -> "Domain A")))
    }
    err.getMessage shouldBe "Competency Framework sector name is required"
  }

  it should "fail when sector domain is empty" in {
    val err = intercept[ClientException] {
      validate(getFramework("sector" -> Map("name" -> "Sector A", "domain" -> "")))
    }
    err.getMessage shouldBe "Competency Framework sector domain is required"
  }

  it should "fail when signupBy is missing" in {
    val err = intercept[ClientException] {
      validate(getFramework("signupBy" -> ""))
    }
    err.getMessage shouldBe "Competency Framework signupBy is required"
  }

  it should "fail when enrollmentType is missing" in {
    val err = intercept[ClientException] {
      validate(getFramework("enrollmentType" -> ""))
    }
    err.getMessage shouldBe "Competency Framework enrollmentType is required"
  }

  it should "fail for Entrance Exam Based enrollment without entranceExam" in {
    val err = intercept[ClientException] {
      validate(getFramework("enrollmentType" -> "Entrance Exam Based"))
    }
    err.getMessage should include("requires entranceExam to be enabled with collectionId provided")
  }

  it should "fail for Entrance Exam Based enrollment when entranceExam is not enabled" in {
    val err = intercept[ClientException] {
      validate(getFramework("enrollmentType" -> "Entrance Exam Based",
        "entranceExam" -> Map("enabled" -> "No", "collectionId" -> "do_course")))
    }
    err.getMessage should include("requires entranceExam to be enabled")
  }

  it should "fail for Entrance Exam Based enrollment without entranceExam collectionId" in {
    val err = intercept[ClientException] {
      validate(getFramework("enrollmentType" -> "Entrance Exam Based",
        "entranceExam" -> Map("enabled" -> "Yes", "collectionId" -> "")))
    }
    err.getMessage should include("requires entranceExam collectionId to be provided")
  }

  it should "pass for Entrance Exam Based enrollment with an enabled entranceExam" in {
    validate(getFramework("enrollmentType" -> "Entrance Exam Based",
      "entranceExam" -> Map("enabled" -> "Yes", "collectionId" -> "do_course")),
      Map("do_course" -> getCourse("do_course", "Live")))
  }

  it should "fail when Competency Framework certificate enabled is not Yes or No" in {
    val err = intercept[ClientException] {
      validate(getFramework("certificate" -> Map("enabled" -> "Maybe")))
    }
    err.getMessage shouldBe "Competency Framework certificate enabled must be 'Yes' or 'No'"
  }

  it should "fail when Competency Level name is missing" in {
    val err = intercept[ClientException] {
      validate(getFramework("children" -> List(getLevel("name" -> ""))))
    }
    err.getMessage shouldBe "Competency Level name is required"
  }

  it should "fail when Competency Level timeLimit enabled is not Yes or No" in {
    val err = intercept[ClientException] {
      validate(getFramework("children" -> List(getLevel("timeLimit" -> Map("enabled" -> "Maybe")))))
    }
    err.getMessage should include("timeLimit enabled must be 'Yes' or 'No'")
  }

  it should "fail when timeLimit is enabled without duration" in {
    val err = intercept[ClientException] {
      validate(getFramework("children" -> List(getLevel("timeLimit" -> Map("enabled" -> "Yes")))))
    }
    err.getMessage should include("timeLimit duration is required when enabled")
  }

  it should "fail when timeLimit duration has no value" in {
    val err = intercept[ClientException] {
      validate(getFramework("children" -> List(getLevel("timeLimit" -> Map("enabled" -> "Yes",
        "duration" -> Map("unit" -> "Days"))))))
    }
    err.getMessage should include("timeLimit duration value is required when enabled")
  }

  it should "fail when timeLimit duration value is less than 1" in {
    val err = intercept[ClientException] {
      validate(getFramework("children" -> List(getLevel("timeLimit" -> Map("enabled" -> "Yes",
        "duration" -> Map("value" -> 0, "unit" -> "Days"))))))
    }
    err.getMessage should include("timeLimit duration value must be at least 1")
  }

  it should "fail when timeLimit duration unit is not Days, Months or Years" in {
    val err = intercept[ClientException] {
      validate(getFramework("children" -> List(getLevel("timeLimit" -> Map("enabled" -> "Yes",
        "duration" -> Map("value" -> 2, "unit" -> "Weeks"))))))
    }
    err.getMessage should include("timeLimit duration unit must be 'Days', 'Months', or 'Years'")
  }

  it should "pass for a valid timeLimit duration" in {
    validate(getFramework("children" -> List(getLevel("timeLimit" -> Map("enabled" -> "Yes",
      "duration" -> Map("value" -> 3, "unit" -> "Months"))))))
  }

  it should "fail when levelExam collectionId is given without passingCriteria" in {
    val err = intercept[ClientException] {
      validate(getFramework("children" -> List(getLevel("levelExam" -> Map("collectionId" -> "do_course")))),
        Map("do_course" -> getCourse("do_course", "Live")))
    }
    err.getMessage should include("levelExam passingCriteria is required when collectionId is provided")
  }

  it should "fail when passingCriteria mustPass is not Yes or No" in {
    val err = intercept[ClientException] {
      validate(getFramework("children" -> List(getLevel("levelExam" -> Map("collectionId" -> "do_course",
        "passingCriteria" -> Map("mustPass" -> "Maybe"))))),
        Map("do_course" -> getCourse("do_course", "Live")))
    }
    err.getMessage should include("passingCriteria mustPass must be 'Yes' or 'No'")
  }

  it should "fail when mustPass is Yes but levelExam collectionId is missing" in {
    val err = intercept[ClientException] {
      validate(getFramework("children" -> List(getLevel("levelExam" -> Map("collectionId" -> "",
        "passingCriteria" -> Map("mustPass" -> "Yes"))))))
    }
    err.getMessage should include("levelExam collectionId is required when passingCriteria mustPass is Yes")
  }

  it should "fail when levelExam collectionId is not a Live Course" in {
    val err = intercept[ClientException] {
      validate(getFramework("children" -> List(getLevel("levelExam" -> Map("collectionId" -> "do_course",
        "passingCriteria" -> Map("mustPass" -> "No"))))),
        Map("do_course" -> getCourse("do_course", "Draft")))
    }
    err.getMessage should include("levelExam collectionId do_course has invalid status: Draft (expected Live)")
  }

  it should "fail when levelExam collectionId is not of contentType Course" in {
    val err = intercept[ClientException] {
      validate(getFramework("children" -> List(getLevel("levelExam" -> Map("collectionId" -> "do_course",
        "passingCriteria" -> Map("mustPass" -> "No"))))),
        Map("do_course" -> getCourse("do_course", "Live", "Resource")))
    }
    err.getMessage should include("levelExam collectionId do_course has invalid contentType: Resource (expected Course)")
  }

  it should "pass when levelExam collectionId is a Live Course with passingCriteria" in {
    validate(getFramework("children" -> List(getLevel("levelExam" -> Map("collectionId" -> "do_course",
      "passingCriteria" -> Map("mustPass" -> "Yes"))))),
      Map("do_course" -> getCourse("do_course", "Live")))
  }

  /**
   * Runs the validator on a Competency Framework whose hierarchy is served from the graph mock.
   * Course nodes are served from getNodeByUniqueId by identifier.
   */
  private def validate(root: Map[String, Any], courses: Map[String, Node] = Map.empty): Unit = {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    // The root node's own fields (sector, signupBy, ...) come from the graph node metadata, children from the hierarchy.
    val rootNode = getNode("do_root", "Competency Framework")
    (root - "children").foreach { case (k, v) => rootNode.getMetadata.put(k, toJava(v)) }
    val nodes: Map[String, Node] = Map("do_root" -> rootNode) ++ courses
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *)
      .onCall((_: String, id: String, _: Boolean, _: Request) => Future(nodes(id.replace(".img", "")))).anyNumberOfTimes()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *)
      .returns(Future(new util.ArrayList[Node]())).anyNumberOfTimes()
    (graphDB.readExternalProps(_: Request, _: List[String])).expects(*, *)
      .returns(Future(getHierarchyResponse(root))).anyNumberOfTimes()
    Await.result(CompetencyFrameworkValidator.validateCompetencyFramework(getRequest(), nodes("do_root")), 10.seconds)
  }

  // Graph node metadata holds java maps and lists, so nested Scala values are converted before use.
  private def toJava(value: Any): AnyRef = value match {
    case m: Map[_, _] =>
      val javaMap = new util.HashMap[String, AnyRef]()
      m.foreach { case (k, v) => javaMap.put(k.toString, toJava(v)) }
      javaMap
    case l: List[_] =>
      val javaList = new util.ArrayList[AnyRef]()
      l.foreach(v => javaList.add(toJava(v)))
      javaList
    case other => other.asInstanceOf[AnyRef]
  }

  private def getHierarchyResponse(root: Map[String, Any]): Response = {
    val response = ResponseHandler.OK()
    response.put("hierarchy", ScalaJsonUtils.serialize(root))
    response
  }

  private def getFramework(overrides: (String, Any)*): Map[String, Any] = Map(
    "identifier" -> "do_root",
    "objectType" -> "Content",
    "primaryCategory" -> "Competency Framework",
    "name" -> "Competency Framework",
    "sector" -> Map("name" -> "Sector A", "domain" -> "Domain A"),
    "signupBy" -> "Learner",
    "enrollmentType" -> "Open",
    "certificate" -> Map("enabled" -> "No"),
    "children" -> List(getLevel())
  ) ++ overrides

  private def getLevel(overrides: (String, Any)*): Map[String, Any] = Map(
    "identifier" -> "do_level",
    "objectType" -> "Content",
    "primaryCategory" -> "Competency Level",
    "name" -> "Level 1",
    "certificate" -> Map("enabled" -> "No"),
    "timeLimit" -> Map("enabled" -> "No")
  ) ++ overrides

  private def getNode(identifier: String, primaryCategory: String): Node = {
    val node = new Node()
    node.setIdentifier(identifier)
    node.setGraphId("domain")
    node.setNodeType("DATA_NODE")
    node.setObjectType("Content")
    node.setMetadata(new util.HashMap[String, AnyRef]() {
      {
        put("identifier", identifier)
        put("primaryCategory", primaryCategory)
        put("objectType", "Content")
        put("name", identifier)
        put("status", "Draft")
        put("channel", "in.ekstep")
      }
    })
    node
  }

  private def getCourse(identifier: String, status: String, contentType: String = "Course"): Node = {
    val node = getNode(identifier, "Course")
    node.getMetadata.put("status", status)
    node.getMetadata.put("contentType", contentType)
    node
  }

  private def getRequest(): Request = {
    val request = new Request()
    request.setContext(new util.HashMap[String, AnyRef]() {
      {
        put("graph_id", "domain")
        put("version", "1.0")
        put("objectType", "Content")
        put("schemaName", "content")
        put("channel", "in.ekstep")
      }
    })
    request
  }
}
