package org.sunbird.actors

import org.apache.commons.lang3.StringUtils
import org.sunbird.actor.core.BaseActor
import org.sunbird.cache.impl.RedisCache
import org.sunbird.common.{JsonUtils, Platform, Slug}
import org.sunbird.common.dto.{Request, Response, ResponseHandler}
import org.sunbird.common.exception.{ClientException, ResourceNotFoundException}
import org.sunbird.graph.OntologyEngineContext
import org.sunbird.graph.dac.model.{Node, SubGraph}
import org.sunbird.graph.nodes.DataNode
import org.sunbird.graph.path.DataSubGraph
import org.sunbird.graph.utils.{NodeUtil, ScalaJsonUtils}
import org.sunbird.managers.FrameworkManager
import org.sunbird.utils.{CategoryCache, FrameworkCache}
import org.sunbird.utils.Constants
import org.sunbird.utils.taxonomy.RequestUtil

import java.util
import javax.inject.Inject
import java.util.concurrent.CompletionException
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters._

class FrameworkActor @Inject()(implicit oec: OntologyEngineContext) extends BaseActor {

  implicit val ec: ExecutionContext = getContext().dispatcher

  override def onReceive(request: Request): Future[Response] = {
    request.getOperation match {
      case Constants.CREATE_FRAMEWORK => create(request)
      case Constants.READ_FRAMEWORK => read(request)
      case Constants.UPDATE_FRAMEWORK => update(request)
      case Constants.RETIRE_FRAMEWORK => retire(request)
      case Constants.PUBLISH_FRAMEWORK => publish(request)
      case Constants.COPY_FRAMEWORK => copy(request)
      case Constants.REVIEW_FRAMEWORK => review(request)
      case Constants.REJECT_FRAMEWORK => reject(request)
      case _ => ERROR(request.getOperation)
    }
  }

  private val REVIEW_ALLOWED_STATUSES: Set[String] = Set("Draft", "Live")

  @throws[Exception]
  private def review(request: Request): Future[Response] =
    FrameworkManager.transitionFrameworkStatus(request, REVIEW_ALLOWED_STATUSES, "Review",
      status => s"Cannot send framework for review: current status is '$status'")

  @throws[Exception]
  private def reject(request: Request): Future[Response] =
    FrameworkManager.transitionFrameworkStatus(request, Set("Review"), "Draft",
      status => s"Cannot reject framework: current status is '$status', expected 'Review'")


  @throws[Exception]
  private def create(request: Request): Future[Response] = {
    RequestUtil.restrictProperties(request)
    val code = request.getRequest.getOrDefault(Constants.CODE, "").asInstanceOf[String]
    val channel = request.getRequest.getOrDefault(Constants.CHANNEL, "").asInstanceOf[String]
    if (StringUtils.isNotBlank(code) && StringUtils.isNotBlank(channel)) {
      request.getRequest.put(Constants.IDENTIFIER, code)
      val getChannelReq = new Request()
      getChannelReq.setContext(new util.HashMap[String, AnyRef]() {
        {
          putAll(request.getContext)
        }
      })
      getChannelReq.getContext.put(Constants.SCHEMA_NAME, Constants.CHANNEL_SCHEMA_NAME)
      getChannelReq.getContext.put(Constants.VERSION, Constants.CHANNEL_SCHEMA_VERSION)
      getChannelReq.put(Constants.IDENTIFIER, channel)
      DataNode.read(getChannelReq).map(node => {
        if (null != node && StringUtils.equalsAnyIgnoreCase(node.getIdentifier, channel)) {
          FrameworkManager.validateTranslationMap(request)
          DataNode.create(request).map(frameNode => {
            ResponseHandler.OK.put(Constants.NODE_ID, frameNode.getIdentifier).put("versionKey", frameNode.getMetadata.get("versionKey"))
          })
        } else throw new ClientException("ERR_INVALID_CHANNEL_ID", "Please provide valid channel identifier")
      }).flatten
    } else throw new ClientException("ERR_INVALID_REQUEST", "Invalid Request. Please Provide Required Properties!")

  }


  private def expectedObjectType(request: Request): String =
    request.getContext.getOrDefault("objectType", "").asInstanceOf[String]

  @throws[Exception]
  private def read(request: Request): Future[Response] = {
    val frameworkId = request.get("identifier").asInstanceOf[String]
    val returnCategories: java.util.List[String] = request.get("categories").asInstanceOf[String].split(",").filter(category => StringUtils.isNotBlank(category) && !StringUtils.equalsIgnoreCase(category, "null")).toList.asJava
    request.getRequest.put("categories", returnCategories)
    if (StringUtils.isNotBlank(frameworkId)) {
      // Single gate, so no store -- present or future -- can answer without being type-checked.
      resolveFramework(request, frameworkId, returnCategories).map(data => {
        FrameworkManager.assertObjectType(expectedObjectType(request),
          Option(data.get("objectType")).map(_.toString).orNull, frameworkId)
        ResponseHandler.OK.put(Constants.FRAMEWORK, data)
      })
    } else throw new ClientException("ERR_INVALID_REQUEST", "Invalid Request. Please Provide Required Properties!")
  }

  // Normalises cache / hierarchy / graph into one map shape for read() to validate.
  private def resolveFramework(request: Request, frameworkId: String, returnCategories: util.List[String]): Future[util.Map[String, AnyRef]] = {
    val cached = FrameworkCache.get(frameworkId, returnCategories)
    if (null != cached) Future(cached)
    else {
      val frameworkData: Future[Map[String, AnyRef]] = if (Platform.getBoolean("service.db.cassandra.enabled", true))
        FrameworkManager.getFrameworkHierarchy(request) else {
        val frameworkStr = RedisCache.get("fw:" + frameworkId, (key: String) => "{}")
        Future(JsonUtils.deserialize(frameworkStr, classOf[java.util.Map[String, AnyRef]]).asScala.toMap)
      }
      frameworkData.map(framework => {
        if (framework.isEmpty) {
          DataNode.read(request).map(node => {
            if (null != node && StringUtils.equalsAnyIgnoreCase(node.getIdentifier, frameworkId))
              NodeUtil.serialize(node, null, request.getContext.get(Constants.SCHEMA_NAME).asInstanceOf[String], request.getContext.get(Constants.VERSION).asInstanceOf[String])
            else throw new ClientException("ERR_INVALID_REQUEST", "Invalid Request. Please Provide Required Properties!")
          })
        } else {
          Future {
            val filterFrameworkData: Map[String, AnyRef] = FrameworkManager.filterFrameworkCategories(framework.asJava, returnCategories)
            FrameworkCache.save(filterFrameworkData, returnCategories)
            filterFrameworkData.asJava
          }
        }
      }).flatten
    }
  }

  @throws[Exception]
  private def update(request: Request): Future[Response] = {
    RequestUtil.restrictProperties(request)
    val frameworkId = request.getContext.getOrDefault(Constants.IDENTIFIER, "").asInstanceOf[String]
    val graphId = request.getContext.getOrDefault("graph_id", "domain").asInstanceOf[String]
    val channel = request.getRequest.getOrDefault(Constants.CHANNEL, "").asInstanceOf[String]
    def doUpdate(): Future[Response] = DataNode.update(request).map(node => {
      ResponseHandler.OK.put("node_id", node.getIdentifier).put("versionKey", node.getMetadata.get("versionKey"))
    })
    FrameworkManager.assertFrameworkEditable(graphId, frameworkId).flatMap { node =>
      FrameworkManager.assertObjectType(expectedObjectType(request), node.getObjectType, frameworkId)
      // The channel is optional on update, as it always was; it is only checked when one is sent.
      if (StringUtils.isBlank(channel)) doUpdate()
      else {
        val getChannelReq = new Request()
        getChannelReq.setContext(new util.HashMap[String, AnyRef]() {
          {
            putAll(request.getContext)
          }
        })
        getChannelReq.getContext.put(Constants.SCHEMA_NAME, Constants.CHANNEL_SCHEMA_NAME)
        getChannelReq.getContext.put(Constants.VERSION, Constants.CHANNEL_SCHEMA_VERSION)
        getChannelReq.put(Constants.IDENTIFIER, channel)
        DataNode.read(getChannelReq).map(channelNode => {
          if (null != channelNode && StringUtils.equalsAnyIgnoreCase(channelNode.getIdentifier, channel)) doUpdate()
          else throw new ClientException("ERR_INVALID_CHANNEL_ID", "Please provide valid channel identifier")
        }).flatten
      }
    }
  }

  @throws[Exception]
  private def retire(request: Request): Future[Response] = {
    val frameworkId = request.getContext.getOrDefault(Constants.IDENTIFIER, "").asInstanceOf[String]
    val graphId = request.getContext.getOrDefault("graph_id", "domain").asInstanceOf[String]
    FrameworkManager.assertFrameworkEditable(graphId, frameworkId).flatMap { node =>
      FrameworkManager.assertObjectType(expectedObjectType(request), node.getObjectType, frameworkId)
      request.getRequest.put("status", "Retired")
      request.getContext.put("versioning", "disabled")
      FrameworkManager.retireImageNode(graphId, frameworkId).flatMap(_ =>
        DataNode.update(request).flatMap(node => {
          val invalidatePublishedSnapshot: Future[Unit] = if (Platform.getBoolean("service.db.cassandra.enabled", true)) {
            request.put("identifier", frameworkId)
            request.put("fields", List("hierarchy"))
            request.put("values", List(""))
            oec.graphService.updateExternalProps(request).map(_ => ())
          } else Future(RedisCache.delete("fw:" + frameworkId))
          invalidatePublishedSnapshot.map(_ => {
            FrameworkCache.delete(frameworkId)
            ResponseHandler.OK.put("node_id", node.getIdentifier).put("identifier", node.getIdentifier)
          })
        })
      )
    }
  }


    @throws[Exception]
  private def publish(request: Request): Future[Response] = {
    RequestUtil.restrictProperties(request)
    val frameworkId = request.getRequest.getOrDefault(Constants.IDENTIFIER, "").asInstanceOf[String]
    val channel = request.getRequest.getOrDefault(Constants.CHANNEL, "").asInstanceOf[String]
    val getChannelReq = new Request()
    getChannelReq.setContext(new util.HashMap[String, AnyRef]() {
      {
        putAll(request.getContext)
      }
    })
    getChannelReq.getContext.put(Constants.SCHEMA_NAME, Constants.CHANNEL_SCHEMA_NAME)
    getChannelReq.getContext.put(Constants.VERSION, Constants.CHANNEL_SCHEMA_VERSION)
    getChannelReq.put(Constants.IDENTIFIER, channel)
    DataNode.read(getChannelReq).map(node => {
      if (null != node && StringUtils.equalsAnyIgnoreCase(node.getIdentifier, channel)) {
        val name = node.getMetadata.getOrDefault("name", "").asInstanceOf[String]
        val description = node.getMetadata.getOrDefault("description", "").asInstanceOf[String]
        request.getRequest.putAll(Map("name" -> name, "description" -> description).asJava)
        if(StringUtils.isNotBlank(frameworkId)){
          val publishReq = new Request(request)
          publishReq.getContext.put(Constants.SCHEMA_NAME, request.getContext.getOrDefault(Constants.SCHEMA_NAME, Constants.FRAMEWORK_SCHEMA_NAME))
          publishReq.getContext.put(Constants.VERSION, request.getContext.getOrDefault(Constants.VERSION, Constants.FRAMEWORK_SCHEMA_VERSION))

          FrameworkManager.publishFramework(publishReq, frameworkId).flatMap { liveNode =>
            val getFrameworkReq = new Request()
            getFrameworkReq.setContext(new util.HashMap[String, AnyRef]() {
              {
                putAll(request.getContext)
              }
            })
            getFrameworkReq.getContext.put(Constants.SCHEMA_NAME, request.getContext.getOrDefault(Constants.SCHEMA_NAME, Constants.FRAMEWORK_SCHEMA_NAME))
            getFrameworkReq.getContext.put(Constants.VERSION, request.getContext.getOrDefault(Constants.VERSION, Constants.FRAMEWORK_SCHEMA_VERSION))
            getFrameworkReq.put(Constants.IDENTIFIER, frameworkId)
            val subGraph: Future[SubGraph] = DataSubGraph.read(getFrameworkReq)
            // A retire that lands while this publish runs clears the stored hierarchy; check again just before
            // writing it, so this publish doesn't put the retired framework's hierarchy back for readers.
            val graphId = request.getContext.getOrDefault("graph_id", "domain").asInstanceOf[String]
            subGraph.flatMap(data => oec.graphService.getNodeByUniqueId(graphId, frameworkId, false, new Request())
              .recoverWith { case e: CompletionException => Future.failed(e.getCause) }
              .map(current => { FrameworkManager.assertNotRetired(current, frameworkId); data }))
              .flatMap(data => {
              val frameworkHierarchy = FrameworkManager.getCompleteMetadata(frameworkId, data, true)
              CategoryCache.setFramework(frameworkId, frameworkHierarchy)
              val hierarchy = ScalaJsonUtils.serialize(frameworkHierarchy)
              // Report success only once the readable hierarchy is stored; a failed write must not look published.
              val persisted: Future[Unit] = if (Platform.getBoolean("service.db.cassandra.enabled", true)) {
                val req = new Request(request)
                req.put("hierarchy", hierarchy)
                req.put("identifier", frameworkId)
                oec.graphService.saveExternalProps(req).map(_ => ())
              } else Future(RedisCache.set("fw:"+frameworkId, hierarchy))
              persisted.map(_ => ResponseHandler.OK.put(Constants.PUBLISH_STATUS, s"Publish Event for Framework Id '${frameworkId}' is pushed Successfully!")
                .put(Constants.IDENTIFIER, frameworkId)
                .put("status", "Live")
                .put("version", liveNode.getMetadata.get("version"))) // business publish-counter, distinct from Constants.VERSION
            })
          }
        } else throw new ClientException("ERR_INVALID_FRAMEWORK_ID", "Please provide valid framework identifier")
      } else throw new ClientException("ERR_INVALID_CHANNEL_ID", "Please provide valid channel identifier")
    }).flatten
  }

  //TODO:
  private def copy(request: Request): Future[Response] = {
    RequestUtil.restrictProperties(request)
    FrameworkManager.copyHierarchy(request)
  }
}