package org.sunbird.actors

import java.util
import akka.actor.Props
import org.apache.commons.lang3.StringUtils
import org.scalamock.scalatest.MockFactory
import org.sunbird.cache.impl.RedisCache
import org.sunbird.common.dto.{Request, Response, ResponseParams}
import org.sunbird.common.exception.ResponseCode
import org.sunbird.graph.{GraphService, OntologyEngineContext}
import org.sunbird.graph.dac.model.{Node, Relation, SearchCriteria, SubGraph}
import org.sunbird.utils.Constants
import scala.collection.JavaConversions.mapAsJavaMap
import scala.concurrent.duration._
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.ExecutionContext.Implicits.global

class FrameworkActorTest extends BaseSpec with MockFactory {

  "FrameworkActor" should "return failed response for 'unknown' operation" in {
    implicit val oec: OntologyEngineContext = new OntologyEngineContext
    testUnknownOperation(Props(new FrameworkActor()), getFrameworkRequest())
  }


  it should "return success response for 'createFramework' operation" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val node = new Node("domain", "DATA_NODE", "Channel")
    node.setIdentifier("channel_test")
    node.setObjectType("Channel")
    node.setMetadata(new util.HashMap[String, AnyRef]() {
      {
        put("identifier", "channel_test");
        put("objectType", "Channel")
        put("name", "Channel")
      }
    })
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node)).anyNumberOfTimes()
    val nodes: util.List[Node] = getFrameworkNode()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(nodes)).anyNumberOfTimes()
    (graphDB.addNode(_: String, _: Node)).expects(*, *).returns(Future(getFrameworkOfNode()))

    val request = getFrameworkRequest()
    request.putAll(mapAsJavaMap(Map("name" ->"framework_test", "code"-> "framework_test", "description" -> "desc_test", "channel"->"channel_test")))
    request.setOperation(Constants.CREATE_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("successful".equals(response.getParams.getStatus))
    assert(response.get(Constants.NODE_ID).equals("framework_test"))
  }

  it should "throw exception if code is sent empty for 'createFramework' operation" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val request = getFrameworkRequest()
    request.putAll(mapAsJavaMap(Map("name" -> "framework_test", "code" -> "", "description" -> "desc_test", "channel" -> "channel_test")))
    request.setOperation(Constants.CREATE_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("failed".equals(response.getParams.getStatus))
  }

  it should "throw exception if channel is not sent in the request for 'createFramework' operation" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val request = getFrameworkRequest()
    request.putAll(mapAsJavaMap(Map("name" -> "framework_test", "code" -> "framework_test", "description" -> "desc_test")))
    request.setOperation(Constants.CREATE_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("failed".equals(response.getParams.getStatus))
  }

  it should "throw exception if invalid translations sent in the request 'createFramework'" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val node = new Node("domain", "DATA_NODE", "Channel")
    node.setIdentifier("channel_test")
    node.setObjectType("Channel")
    node.setMetadata(new util.HashMap[String, AnyRef]() {
      {
        put("identifier", "channel_test");
        put("objectType", "Channel")
        put("name", "Channel")
      }
    })
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node)).anyNumberOfTimes()
    val nodes: util.List[Node] = getFrameworkNode()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(nodes)).anyNumberOfTimes()
    val translations = new java.util.HashMap[String, String]()
    translations.put("sta", "trnm")
    val request = getFrameworkRequest()
    request.put("translations", translations)
    request.putAll(mapAsJavaMap(Map("name" -> "framework_test", "code" -> "framework_test", "description" -> "desc_test", "channel" -> "channel_test")))
    request.setOperation(Constants.CREATE_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("failed".equals(response.getParams.getStatus))
    assert(StringUtils.equalsIgnoreCase(response.getParams.getErrmsg, "Please Provide Valid Language Code For translations. Valid Language Codes are : [as, bn, en, gu, hi, hoc, jun, ka, mai, mr, unx, or, san, sat, ta, te, urd, pj]"))

  }

  it should "throw exception if empty channel identifier is sent in the request 'createFramework' operation" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val node = new Node("domain", "DATA_NODE", "Channel")
    node.setIdentifier("")
    node.setObjectType("Channel")
    node.setMetadata(new util.HashMap[String, AnyRef]() {
      {
        put("identifier", "channel_test");
        put("objectType", "Channel")
        put("name", "Channel")
      }
    })
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node)).anyNumberOfTimes()
    val request = getFrameworkRequest()
    request.putAll(mapAsJavaMap(Map("name" -> "framework_test", "code" -> "framework_test", "description" -> "desc_test", "channel" -> "channel_test")))
    request.setOperation(Constants.CREATE_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("failed".equals(response.getParams.getStatus))
  }

  it should "return success response for updateFramework" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val node = getValidNode()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node)).anyNumberOfTimes()
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).returns(Future(getValidNode()))
    val nodes: util.List[Node] = getFrameworkNode()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(nodes)).anyNumberOfTimes()

    val request = getFrameworkRequest()
    request.putAll(mapAsJavaMap(Map("description" -> "test desc")))
    request.setOperation(Constants.UPDATE_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("successful".equals(response.getParams.getStatus))
  }

  it should "return success response for 'retireCategory' operation" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val node = getValidNode()
    node.setObjectType("Framework")
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node))
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).returns(Future(node))

    val nodes: util.List[Node] = getFrameworkNode()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(nodes)).anyNumberOfTimes()

    val request = getFrameworkRequest()
    request.getContext.put("identifier", "framework_test");
    request.getRequest.put("identifier", "framework_test")
    request.setOperation(Constants.RETIRE_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("successful".equals(response.getParams.getStatus))
  }

  it should "return success response for 'copyFramework' operation" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val node = getFrameworkOfNode()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node)).anyNumberOfTimes()
    (graphDB.addNode(_: String, _: Node)).expects(*, *).returns(Future(node)).anyNumberOfTimes()
    val nodes: util.List[Node] = getCategoryNode()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(nodes)).anyNumberOfTimes()

    val request = getFrameworkRequest()
    request.putAll(mapAsJavaMap(Map(Constants.IDENTIFIER -> "NCF", "createdBy" -> "username_1", Constants.CODE -> "NCF_COPY")))
    request.setOperation(Constants.COPY_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("successful".equals(response.getParams.getStatus))
    assert(response.getResult.containsKey(Constants.NODE_ID))
  }

  it should "throw exception if code not sent in the request 'copyFramework' operation" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val node = getFrameworkOfNode()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node)).anyNumberOfTimes()
    (graphDB.addNode(_: String, _: Node)).expects(*, *).returns(Future(node)).anyNumberOfTimes()
    val nodes: util.List[Node] = getCategoryNode()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(nodes)).anyNumberOfTimes()

    val request = getFrameworkRequest()
    request.putAll(mapAsJavaMap(Map(Constants.IDENTIFIER -> "NCF")))
    request.setOperation(Constants.COPY_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("failed".equals(response.getParams.getStatus))
    assert("ERR_FRAMEWORK_CODE_REQUIRED".equals(response.getParams.getErr))
  }

  it should "throw exception if code & identifier values same in the request 'copyFramework' operation" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val node = getFrameworkOfNode()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node)).anyNumberOfTimes()
    (graphDB.addNode(_: String, _: Node)).expects(*, *).returns(Future(node)).anyNumberOfTimes()
    val nodes: util.List[Node] = getCategoryNode()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(nodes)).anyNumberOfTimes()

    val request = getFrameworkRequest()
    request.putAll(mapAsJavaMap(Map(Constants.IDENTIFIER -> "NCF", Constants.CODE -> "NCF")))
    request.setOperation(Constants.COPY_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("failed".equals(response.getParams.getStatus))
    assert("ERR_FRAMEWORKID_CODE_MATCHES".equals(response.getParams.getErr))
  }

  it should "return success response for 'publishFramework' operation" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val node = new Node("domain", "DATA_NODE", "Channel")
    node.setIdentifier("sunbird")
    node.setObjectType("Channel")
    node.setMetadata(new util.HashMap[String, AnyRef]() {
      {
        put("identifier", "sunbird");
        put("objectType", "Channel")
        put("name", "Channel")
      }
    })
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node)).anyNumberOfTimes()
    val subGraph = getSubGraphData()
    (graphDB.getSubGraph(_: String, _: String, _: Int)).expects(*, *, *).returns(Future(subGraph)).anyNumberOfTimes()
    (graphDB.saveExternalProps(_: Request)).expects(*).returns(Future(getSuccessfulResponse())).anyNumberOfTimes

    val request = getFrameworkRequest()
    request.getContext.put(Constants.IDENTIFIER, "framework_test")
    request.putAll(mapAsJavaMap(Map(Constants.IDENTIFIER -> "framework_test", "channel" -> "sunbird")))
    request.setOperation(Constants.PUBLISH_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("successful".equals(response.getParams.getStatus))
  }

  it should "return success response for 'readFramework' operation" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    (graphDB.readExternalProps(_: Request, _: List[String])).expects(*, *).returns(Future(new Response()))
    val node = getValidNode()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node)).anyNumberOfTimes()
//    val frameworkMetadata = """{"name":"Framework1"}"""
//    val cacheKey = "fw_framework_test_categories_test"
//    RedisCache.set(cacheKey, frameworkMetadata)
    val request = getFrameworkRequest()
    request.getContext.put("identifier", "frameworkTest")
    request.putAll(mapAsJavaMap(Map("identifier" -> "framework_test", "channel" -> "sunbird", Constants.CATEGORIES -> "")))
    request.setOperation(Constants.READ_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("successful".equals(response.getParams.getStatus))
  }


  it should "fail 'reviewFramework' operation when the framework has no categories" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    (graphDB.getSubGraph(_: String, _: String, _: Int)).expects(*, *, *).returns(Future(new SubGraph(Map[String, Node](), new util.ArrayList[Relation]()))).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(getValidNode())).anyNumberOfTimes()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(getFrameworkNode())).anyNumberOfTimes()

    val request = getFrameworkRequest()
    request.getContext.put(Constants.IDENTIFIER, "framework_test")
    request.getRequest.put(Constants.IDENTIFIER, "framework_test")
    request.setOperation(Constants.REVIEW_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("failed".equals(response.getParams.getStatus))
    assert("ERR_INVALID_FRAMEWORK".equals(response.getParams.getErr))
  }

  it should "return success response for 'rejectFramework' operation when framework is in Review" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val node = getValidNode()
    node.getMetadata.put("status", "Review")
    node.getMetadata.put("versionKey", "1234")
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node)).anyNumberOfTimes()
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).returns(Future(node))
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(getFrameworkNode())).anyNumberOfTimes()

    val request = getFrameworkRequest()
    request.getContext.put(Constants.IDENTIFIER, "framework_test")
    request.getRequest.put(Constants.IDENTIFIER, "framework_test")
    request.setOperation(Constants.REJECT_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("successful".equals(response.getParams.getStatus))
    assert("framework_test".equals(response.getResult.get(Constants.NODE_ID)))
    assert("Draft".equals(request.getRequest.get(Constants.STATUS)))
    assert("Review".equals(request.getRequest.get("prevStatus")))
  }

  it should "fail 'rejectFramework' operation when framework is not in Review" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val node = getValidNode()
    node.getMetadata.put("status", "Draft")
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(node)).anyNumberOfTimes()

    val request = getFrameworkRequest()
    request.getContext.put(Constants.IDENTIFIER, "framework_test")
    request.getRequest.put(Constants.IDENTIFIER, "framework_test")
    request.setOperation(Constants.REJECT_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("failed".equals(response.getParams.getStatus))
    assert("ERR_INVALID_REQUEST".equals(response.getParams.getErr))
    assert("Framework not in Review status.".equals(response.getParams.getErrmsg))
  }

  it should "return framework from the graph for 'readFramework' in edit mode" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    (graphDB.getSubGraph(_: String, _: String, _: Int)).expects(*, *, *).returns(Future(new SubGraph(Map[String, Node](), new util.ArrayList[Relation]()))).anyNumberOfTimes()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).returns(Future(getValidNode())).anyNumberOfTimes()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(getFrameworkNode())).anyNumberOfTimes()

    val request = getFrameworkRequest()
    request.getContext.put("identifier", "framework_test")
    request.putAll(mapAsJavaMap(Map(Constants.IDENTIFIER -> "framework_test", Constants.CATEGORIES -> "", Constants.MODE -> "edit")))
    request.setOperation(Constants.READ_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("successful".equals(response.getParams.getStatus))
    assert(response.getResult.containsKey(Constants.FRAMEWORK))
  }

  it should "fail 'readFramework' in edit mode when identifier is blank" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val request = getFrameworkRequest()
    request.putAll(mapAsJavaMap(Map(Constants.IDENTIFIER -> "", Constants.CATEGORIES -> "", Constants.MODE -> "edit")))
    request.setOperation(Constants.READ_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("failed".equals(response.getParams.getStatus))
    assert("ERR_INVALID_REQUEST".equals(response.getParams.getErr))
  }

  it should "set status Live with prevStatus and lastStatusChangedOn for 'publishFramework' operation" in {
    implicit val oec: OntologyEngineContext = mock[OntologyEngineContext]
    val graphDB = mock[GraphService]
    (oec.graphService _).expects().returns(graphDB).anyNumberOfTimes()
    val channel = new Node("domain", "DATA_NODE", "Channel")
    channel.setIdentifier("sunbird")
    channel.setObjectType("Channel")
    channel.setMetadata(new util.HashMap[String, AnyRef]() {
      {
        put("identifier", "sunbird")
        put("objectType", "Channel")
        put("name", "Channel")
      }
    })
    val framework = getValidNode()
    framework.getMetadata.put("status", "Draft")
    val updated = Promise[Node]()
    (graphDB.getNodeByUniqueId(_: String, _: String, _: Boolean, _: Request)).expects(*, *, *, *).onCall((_: String, id: String, _: Boolean, _: Request) => Future(if (id == "sunbird") channel else framework)).anyNumberOfTimes()
    (graphDB.getSubGraph(_: String, _: String, _: Int)).expects(*, *, *).returns(Future(new SubGraph(Map("framework_test" -> framework), new util.ArrayList[Relation]()))).anyNumberOfTimes()
    (graphDB.saveExternalProps(_: Request)).expects(*).returns(Future(getSuccessfulResponse())).anyNumberOfTimes()
    (graphDB.getNodeByUniqueIds(_: String, _: SearchCriteria)).expects(*, *).returns(Future(getFrameworkNode())).anyNumberOfTimes()
    (graphDB.upsertNode(_: String, _: Node, _: Request)).expects(*, *, *).onCall((_: String, n: Node, _: Request) => {
      updated.trySuccess(n)
      Future(n)
    })

    val request = getFrameworkRequest()
    request.getContext.put(Constants.IDENTIFIER, "framework_test")
    request.putAll(mapAsJavaMap(Map(Constants.IDENTIFIER -> "framework_test", "channel" -> "sunbird")))
    request.setOperation(Constants.PUBLISH_FRAMEWORK)
    val response = callActor(request, Props(new FrameworkActor()))
    assert("successful".equals(response.getParams.getStatus))

    val saved = Await.result(updated.future, 10.seconds)
    assert("Live".equals(saved.getMetadata.get("status")))
    assert("Draft".equals(saved.getMetadata.get("prevStatus")))
    assert(saved.getMetadata.get("lastStatusChangedOn") != null)
  }

  private def getFrameworkOfNode(): Node = {
    val node = new Node()
    node.setIdentifier("framework_test")
    node.setNodeType("DATA_NODE")
    node.setObjectType("Framework")
    node.setMetadata(new util.HashMap[String, AnyRef]() {
      {
        put("identifier", "framework_test")
        put("objectType", "Framework")
        put("name", "framework_test")
        put("code", "framework_test")
        put("channel", "channel_test")
      }
    })
    node
  }

  private def getValidNode(): Node = {
    val node = new Node()
    node.setIdentifier("framework_test")
    node.setGraphId("domain")
    node.setNodeType("DATA_NODE")
    node.setObjectType("Framework")
    node.setMetadata(new util.HashMap[String, AnyRef]() {
      {
        put("code", "framework_test")
        put("objectType", "Framework")
        put("name", "framework_test")
        put("channel", "sunbird")
      }
    })
    node
  }

  private def getFrameworkRequest(): Request = {
    val request = new Request()
    request.setContext(getContext())
    request
  }

  private def getContext(): util.Map[String, AnyRef] = new util.HashMap[String, AnyRef]() {
    {
      put("graph_id", "domain")
      put("version", "1.0")
      put("objectType", "Framework")
      put("schemaName", "framework")

    }
  }

  private def getFramwrokRequest(): Request = {
    val request = new Request()
    request.setContext(new util.HashMap[String, AnyRef]() {
      {
        put("graph_id", "domain")
        put("version", "1.0")
        put("objectType", "Framework")
        put("schemaName", "framework")
        put("channel", "sunbird")
      }
    })
    request.setObjectType("Framework")
    request
  }

  def getSubGraphData(): SubGraph = {
    val nodeMap: Map[String, Node] = Map("framework_test" -> getValidNode())
    val relationsList: util.List[Relation] = new util.ArrayList[Relation]()
    val subGraphFData = new SubGraph(nodeMap, relationsList)
    subGraphFData
  }

  def getSuccessfulResponse(): Response = {
    val response = new Response
    response.setVer("3.0")
    val responseParams = new ResponseParams
    responseParams.setStatus("successful")
    response.setParams(responseParams)
    response.setResponseCode(ResponseCode.OK)
    response
  }

}
