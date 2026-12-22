package org.sunbird.managers

import org.apache.commons.io.FileUtils
import org.apache.commons.lang3.StringUtils
import org.sunbird.cloudstore.StorageService
import org.sunbird.common.Platform
import org.sunbird.common.dto.{Request, Response, ResponseHandler}
import org.sunbird.common.exception.{ClientException, ResourceNotFoundException, ResponseCode}
import org.sunbird.graph.OntologyEngineContext
import org.sunbird.graph.common.enums.SystemProperties
import org.sunbird.graph.dac.model.{Filter, MetadataCriterion, Node, SearchConditions, SearchCriteria}
import org.sunbird.graph.nodes.DataNode
import org.sunbird.telemetry.logger.TelemetryManager
import org.sunbird.utils.{Constants, CsvUtil, FutureUtil}
import org.sunbird.utils.taxonomy.TaxonomyUtil

import java.io.File
import java.util
import java.util.Locale
import java.util.concurrent.CompletionException
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters._

object TermBulkManager {

  private val SEQUENCE_RELATION = "hasSequenceMember"
  private val ASSOCIATION_RELATION = "associatedTo"


  private def commitClassification(request: Request, graphId: String, frameworkId: String, attachedCategories: Set[String],
                                   result: TermSheetClassifier.ClassificationResult)
                                   (implicit oec: OntologyEngineContext, ec: ExecutionContext): Future[Response] = {
    // The sheet's category is matched to the framework's case-insensitively, but terms are later found by an
    // exact match on their stored category, so store the framework's own spelling of it.
    val byCategory: Map[String, List[TermSheetReader.SheetRow]] = result.creates.map(_._1)
      .groupBy(row => canonicalCategory(attachedCategories, row.category))

    val createFutures: Future[List[(TermSheetReader.SheetRow, Either[(String, String), String])]] =
      Future.sequence(byCategory.toList.map { case (category, categoryRows) =>
        val categoryId = TaxonomyUtil.generateIdentifier(frameworkId, category)
        validateCategoryInstance(frameworkId, category).flatMap { categoryNode =>
          val startIndex: Int = TaxonomyUtil.getNextSequenceIndex(categoryNode)
          FutureUtil.sequentially(categoryRows.sortBy(_.index).zipWithIndex) { case (row, posInCategory) =>
            val rowData = new util.HashMap[String, AnyRef]()
            rowData.put(Constants.CODE, row.code)
            rowData.put("name", row.name)
            rowData.put("description", row.description)
            createRow(request, categoryId, category, startIndex + posInCategory, row.index, row.code, rowData)
              .map(result => (row, result))
          }
        }
      }).map(_.flatten)

    createFutures.flatMap { createResults =>
      val createIdByRowIndex: Map[Int, String] = createResults.collect {
        case (row, Right(identifier)) => row.index -> identifier
      }.toMap
      val createFailureByIndex: Map[Int, (String, String)] = createResults.collect {
        case (row, Left(err)) => row.index -> err
      }.toMap

      if (createFailureByIndex.nonEmpty) {
        Future(TermSheetClassifier.buildCommitFailureResponse(result, createFailureByIndex, createIdByRowIndex.keySet,
          "ERR_COMMIT_FAILED", "Commit aborted: one or more rows failed to write. Any sibling rows that " +
            "already wrote were left as-is (not rolled back) -- see each row's own errCode."))
      } else {
        val createAssocRows: List[util.Map[String, AnyRef]] = result.creates.flatMap { case (row, ids) =>
          createIdByRowIndex.get(row.index).map(id => buildAssociateRow(id, ids, None, None))
        }
        // A term whose category link failed to save gets it back, placed after the category's current members
        // as a create would be. Read after the creates above, so their positions are counted.
        val unlinkedByCategory: Map[String, List[TermSheetClassifier.ActiveTerm]] = result.updates.map(_._1)
          .filter(TermSheetClassifier.missingCategoryLink).groupBy(t => canonicalCategory(attachedCategories, t.category))
        val restoredLinks: Future[Map[String, util.Map[String, AnyRef]]] =
          Future.sequence(unlinkedByCategory.toList.map { case (category, terms) =>
            validateCategoryInstance(frameworkId, category).map { categoryNode =>
              val start: Int = TaxonomyUtil.getNextSequenceIndex(categoryNode)
              terms.zipWithIndex.map { case (term, i) =>
                val link = new util.HashMap[String, AnyRef]()
                link.put("identifier", categoryNode.getIdentifier)
                link.put("index", Integer.valueOf(start + i))
                term.identifier -> (link: util.Map[String, AnyRef])
              }
            }
          }).map(_.flatten.toMap)

        val associateFuture: Future[util.List[util.Map[String, AnyRef]]] = restoredLinks.flatMap { links =>
          val updateAssocRows: List[util.Map[String, AnyRef]] = result.updates.map { case (term, row, ids) =>
            val assocRow = buildAssociateRow(term.identifier, ids,
              if (row.name != term.name) Some(row.name) else None,
              if (row.description != term.description) Some(row.description) else None)
            links.get(term.identifier).foreach(link => assocRow.put("categories", new util.ArrayList[util.Map[String, AnyRef]](util.Arrays.asList(link))))
            assocRow
          }
          val combinedRows: util.List[util.Map[String, AnyRef]] = (createAssocRows ++ updateAssocRows).asJava
          if (combinedRows.isEmpty) Future(new util.ArrayList[util.Map[String, AnyRef]]()) else associateTerms(combinedRows)
        }

        val identifierToRowIndex: Map[String, Int] =
          createIdByRowIndex.map { case (idx, id) => id -> idx } ++
            result.updates.map { case (term, row, _) => term.identifier -> row.index }.toMap

        associateFuture.flatMap { associateResults =>
          val associateFailureByIndex: Map[Int, (String, String)] = associateResults.asScala.flatMap { row =>
            if ("FAILED".equals(row.get("status")))
              identifierToRowIndex.get(row.get("identifier").asInstanceOf[String])
                .map(idx => idx -> (row.get("errCode").asInstanceOf[String], row.get("errMsg").asInstanceOf[String]))
            else None
          }.toMap

          if (associateFailureByIndex.nonEmpty) {
            val associateSuccessIndices: Set[Int] = associateResults.asScala.collect {
              case row if "SUCCESS".equals(row.get("status")) => identifierToRowIndex.get(row.get("identifier").asInstanceOf[String])
            }.flatten.toSet
            Future(TermSheetClassifier.buildCommitFailureResponse(result, associateFailureByIndex,
              createIdByRowIndex.keySet ++ associateSuccessIndices,
              "ERR_ASSOCIATE_FAILED", "Commit aborted: one or more rows failed during metadata/association write. " +
                "Any sibling rows that already wrote (creates, and other association updates) were left as-is " +
                "(not rolled back) -- see each row's own errCode."))
          } else {
            val retireFuture: Future[util.Map[String, Node]] =
              if (result.retireIdentifiers.isEmpty) Future(new util.HashMap[String, Node]())
              else {
                val bulkReq = new Request()
                bulkReq.setContext(new util.HashMap[String, AnyRef]() {{ put("graph_id", graphId) }})
                bulkReq.put("identifiers", result.retireIdentifiers.asJava)
                bulkReq.put("metadata", new util.HashMap[String, AnyRef]() {{ put("status", "Retired") }})
                DataNode.bulkUpdate(bulkReq)
              }
            retireFuture.map(_ => TermSheetClassifier.buildCommitSuccessResponse(result))
          }
        }
      }
    }
  }

  private[managers] def createRow(request: Request, categoryId: String, category: String, seqIndex: Int, reportIndex: Int,
                                   code: String, row: util.Map[String, AnyRef], dataModifier: Node => Node = (n => n))
                                  (implicit oec: OntologyEngineContext, ec: ExecutionContext): Future[Either[(String, String), String]] = {
    val categoryList = new util.ArrayList[util.Map[String, AnyRef]]()
    val relationMap = new util.HashMap[String, AnyRef]()
    relationMap.put("identifier", categoryId)
    relationMap.put("index", seqIndex.asInstanceOf[Integer])
    categoryList.add(relationMap)

    val rowRequest = new Request(request, request.getObjectType)
    rowRequest.setRequest(new util.HashMap[String, AnyRef](row))
    rowRequest.getRequest.put(Constants.CATEGORY, category)
    rowRequest.getRequest.put(Constants.IDENTIFIER, TaxonomyUtil.generateIdentifier(categoryId, code))
    rowRequest.put("categories", categoryList)

    Future(rowRequest).flatMap(DataNode.create(_, dataModifier)).map(termNode => Right(termNode.getIdentifier)) recover {
      case e: ClientException if TaxonomyUtil.isDuplicateCode(e) =>
        Left("ERR_DUPLICATE_CODE" -> s"Term with code '$code' already exists")
      case e: ClientException =>
        Left("ERR_TERM_CODE_REQUIRED" -> "Unique code is required for Term")
      case e: Exception =>
        Left(ResponseCode.SERVER_ERROR.name -> "Internal Server Error")
    }
  }

  private[managers] def canonicalCategory(attachedCategories: Set[String], category: String): String =
    attachedCategories.find(_.equalsIgnoreCase(category.trim)).getOrElse(category)

  private def buildAssociateRow(identifier: String, resolvedIdentifiers: List[String], name: Option[String], description: Option[String]): util.Map[String, AnyRef] = {
    val m = new util.HashMap[String, AnyRef]()
    m.put(Constants.IDENTIFIER, identifier)
    val assoc = new util.ArrayList[util.Map[String, AnyRef]]()
    resolvedIdentifiers.foreach(id => assoc.add(new util.HashMap[String, AnyRef]() {
      {
        put("identifier", id)
      }
    }))
    m.put("associations", assoc)
    name.foreach(n => m.put("name", n))
    description.foreach(d => m.put("description", d))
    m
  }

    def associateTerms(rows: util.List[util.Map[String, AnyRef]])(implicit oec: OntologyEngineContext, ec: ExecutionContext): Future[util.List[util.Map[String, AnyRef]]] =
    Future.sequence(rows.asScala.zipWithIndex.map { case (row, i) => updateOneRow(row, i) }.toList).map(_.asJava)

  // framework: when set, the row's term must belong to it (the bulk update API). The commit path passes
  // None: its rows are terms it has just selected or created for its own framework.
  private def updateOneRow(row: util.Map[String, AnyRef], index: Int, framework: Option[String] = None)
                          (implicit oec: OntologyEngineContext, ec: ExecutionContext): Future[util.Map[String, AnyRef]] = {
    val identifier = row.getOrDefault(Constants.IDENTIFIER, "").asInstanceOf[String]
    val metadata = new util.HashMap[String, AnyRef](row)
    metadata.remove(Constants.IDENTIFIER)

    val rowRequest = new Request()
    rowRequest.setObjectType("Term")
    rowRequest.setContext(new util.HashMap[String, AnyRef]() {
      {
        put("graph_id", "domain")
        put(Constants.VERSION, Constants.TERM_SCHEMA_VERSION)
        put(Constants.SCHEMA_NAME, Constants.TERM_SCHEMA_NAME)
        put("objectType", "Term")
      }
    })
    rowRequest.setRequest(metadata)
    rowRequest.getContext.put(Constants.IDENTIFIER, identifier)

    def failureRow(errCode: String, errMsg: String): util.Map[String, AnyRef] = {
      val row = new util.HashMap[String, AnyRef]()
      row.put("index", index.asInstanceOf[Integer])
      row.put("identifier", identifier)
      row.put("status", "FAILED")
      row.put("errCode", errCode)
      row.put("errMsg", errMsg)
      row
    }

    // DataNode.update validates against the stored node's own schema, so declaring "Term" above does not
    // stop an identifier of another type (a Framework, a Content) from being written through this API.
    // An empty associations list means "remove them all", but the graph update only works out which links
    // to delete when the request names at least one link, so those are removed explicitly after the update.
    val clearsAssociations = row.get("associations") match {
      case l: util.List[_] => l.isEmpty
      case _ => false
    }
    val termOnly: Future[Node] = oec.graphService.getNodeByUniqueId("domain", identifier, framework.isDefined || clearsAssociations, new Request())
      .recoverWith { case e: CompletionException => Future.failed(e.getCause) }
      .map { node =>
        if (!StringUtils.equalsIgnoreCase(Option(node.getObjectType).getOrElse("").replace("Image", ""), "Term"))
          throw new ClientException("ERR_INVALID_TERM", s"Identifier '$identifier' is not a Term")
        framework.foreach { fw =>
          val category = Option(node.getMetadata).flatMap(md => Option(md.get(Constants.CATEGORY))).map(_.toString).getOrElse("")
          if (!belongsToFramework(fw, node, Set(category)))
            throw new ClientException("ERR_TERM_NOT_IN_FRAMEWORK", s"Term '$identifier' does not belong to framework '$fw'")
        }
        node
      }

    termOnly.flatMap(stored => DataNode.update(rowRequest).flatMap { updated =>
      val existing = Option(stored.getOutRelations).map(_.asScala.toList).getOrElse(Nil)
        .filter(r => clearsAssociations && StringUtils.equals(r.getRelationType, ASSOCIATION_RELATION))
      if (existing.isEmpty) Future(updated)
      else oec.graphService.removeRelation("domain", existing.map { r =>
        val m = new util.HashMap[String, AnyRef]()
        m.put("startNodeId", r.getStartNodeId); m.put("endNodeId", r.getEndNodeId); m.put("relation", r.getRelationType)
        m: util.Map[String, AnyRef]
      }.asJava).map(_ => updated)
    }).map { node =>
      val row = new util.HashMap[String, AnyRef]()
      row.put("index", index.asInstanceOf[Integer])
      row.put("identifier", node.getIdentifier)
      row.put("status", "SUCCESS")
      row
    } recover {
      case e: ResourceNotFoundException => failureRow("RESOURCE_NOT_FOUND", e.getMessage)
      case e: ClientException => failureRow(e.getErrCode, e.getMessage)
      case e: Exception =>
        TelemetryManager.error(s"TermBulkManager: failed to update term $identifier", e)
        failureRow(ResponseCode.SERVER_ERROR.name, "Internal Server Error")
    }
  }

  def bulkUpdateTerm(request: Request)(implicit oec: OntologyEngineContext, ec: ExecutionContext): Future[Response] = {
    // Scoped to one framework, as the single-term update is, so the identifiers it accepts are that
    // framework's terms rather than any Term in the graph.
    val frameworkId = Option(request.getRequest.get(Constants.FRAMEWORK)).map(_.toString.trim).getOrElse("")
    if (frameworkId.isEmpty) throw new ClientException("ERR_INVALID_FRAMEWORK_ID", "Please provide a valid framework identifier")
    val rows: util.List[util.Map[String, AnyRef]] = request.getRequest.get("terms") match {
      case r: util.List[_] => r.asInstanceOf[util.List[util.Map[String, AnyRef]]]
      case _ => throw new ClientException("ERR_INVALID_TERM_REQUEST", "Invalid Request! Please Provide Valid Request.")
    }
    // Check every row before any is written, so a malformed one can't fail the request half-way.
    if (rows.asScala.exists(row => !row.isInstanceOf[util.Map[_, _]] || (row.get(Constants.IDENTIFIER) match {
      case id: String => StringUtils.isBlank(id)
      case _ => true
    })))
      throw new ClientException("ERR_INVALID_TERM_REQUEST", "Every term needs an identifier.")
    // A term's category and hierarchy links decide which framework it belongs to; this update changes a term
    // within its framework, not where it sits.
    val placementKeys = List(Constants.CATEGORY, "categories", "parents", "children")
    rows.asScala.flatMap(row => placementKeys.filter(row.containsKey)).headOption.foreach(key =>
      throw new ClientException("ERR_INVALID_TERM_REQUEST", s"'$key' can't be changed through the bulk term update."))
    val graphId = request.getContext.getOrDefault("graph_id", "domain").asInstanceOf[String]
    FrameworkManager.assertFrameworkEditable(graphId, frameworkId).flatMap { _ =>
      Future.sequence(rows.asScala.zipWithIndex.map { case (row, i) => updateOneRow(row, i, Some(frameworkId)) }.toList)
    }.map { results =>
      val resultsJava = results.asJava
      if (results.exists(r => "FAILED".equals(r.get("status"))))
        ResponseHandler.ERROR(ResponseCode.PARTIAL_SUCCESS, ResponseCode.PARTIAL_SUCCESS.name, "Partial Success", "results", resultsJava)
      else
        ResponseHandler.OK.put("results", resultsJava)
    }
  }



  private[managers] def validateCategoryInstance(frameworkId: String, category: String)
                                                 (implicit oec: OntologyEngineContext, ec: ExecutionContext): Future[Node] = {
    if (frameworkId.isEmpty) throw new ClientException("ERR_INVALID_FRAMEWORK_ID", s"Invalid FrameworkId: '${frameworkId}' for Term ")
    if (category.isEmpty) throw new ClientException("ERR_INVALID_CATEGORY_ID", s"Invalid CategoryId: '${category}' for Term")
    TaxonomyUtil.validateCategoryInstance(frameworkId, category,
      "ERR_CHANNEL_NOT_FOUND/ ERR_FRAMEWORK_NOT_FOUND", s"Given channel/framework is not related to given category")
  }

  private def queryFrameworkNodes(graphId: String, frameworkId: String, objectTypes: List[String], statusFilter: Filter,
                                   categories: Set[String])
                                  (implicit oec: OntologyEngineContext, ec: ExecutionContext): Future[List[Node]] = {
    if (categories.isEmpty) Future(List.empty)
    else {
      val filters = new util.ArrayList[Filter]()
      filters.add(new Filter(SystemProperties.IL_FUNC_OBJECT_TYPE.name(), SearchConditions.OP_IN, objectTypes.asJava))
      filters.add(new Filter("category", SearchConditions.OP_IN, new util.ArrayList[String](categories.asJavaCollection)))
      filters.add(statusFilter)
      val mc = MetadataCriterion.create(filters)
      val criteria = new SearchCriteria { { addMetadata(mc); setCountQuery(false); setGraphId(graphId) } }
      oec.graphService.getNodeByUniqueIds(graphId, criteria).map { nodes =>
        nodes.asScala.filter(n => belongsToFramework(frameworkId, n, categories)).toList
      }
    }
  }

  /**
   * Whether a term (read with its relations) belongs to the framework, within the given categories: the
   * framework's category instance links to it with hasSequenceMember, which every create path sets and
   * editing the term's code doesn't change, or its id is the one built from the framework, its category and
   * its code, for terms that lack the link. An id prefix can't be used: framework `fw1` would also take
   * framework `fw1_extra`'s terms.
   */
  private[managers] def belongsToFramework(frameworkId: String, n: Node, categories: Set[String]): Boolean = {
    val categoryInstanceIds: Set[String] =
      categories.map(c => TaxonomyUtil.generateIdentifier(frameworkId, c).toLowerCase(Locale.ROOT))
    val linkedFromCategoryInstance = Option(n.getInRelations).exists(_.asScala.exists { r =>
      StringUtils.equals(r.getRelationType, SEQUENCE_RELATION) &&
        Option(r.getStartNodeId).exists(id => categoryInstanceIds.contains(id.replace(".img", "").toLowerCase(Locale.ROOT)))
    })
    lazy val idBuiltFromCode = {
      val md = n.getMetadata
      scala.util.Try(TaxonomyUtil.generateIdentifier(
        TaxonomyUtil.generateIdentifier(frameworkId, Option(md.get("category")).map(_.toString).getOrElse("")),
        Option(md.get("code")).map(_.toString).getOrElse("")))
        .toOption.exists(expected => StringUtils.equalsIgnoreCase(n.getIdentifier, expected))
    }
    linkedFromCategoryInstance || idBuiltFromCode
  }

  private[managers] def fetchActiveTerms(graphId: String, frameworkId: String, categories: Set[String])
                                         (implicit oec: OntologyEngineContext, ec: ExecutionContext): Future[List[TermSheetClassifier.ActiveTerm]] =
    queryFrameworkNodes(graphId, frameworkId, List("Term"), new Filter("status", SearchConditions.OP_NOT_EQUAL, "Retired"), categories).map { nodes =>
      nodes.map { n =>
        val md = n.getMetadata
        TermSheetClassifier.ActiveTerm(
          identifier = n.getIdentifier,
          category = md.getOrDefault("category", "").asInstanceOf[String],
          code = md.getOrDefault("code", "").asInstanceOf[String],
          name = md.getOrDefault("name", "").asInstanceOf[String],
          description = md.getOrDefault("description", "").asInstanceOf[String],
          status = md.getOrDefault("status", "").asInstanceOf[String],
          associations = Option(n.getOutRelations).map(_.asScala
            .filter(r => StringUtils.equals(r.getRelationType, ASSOCIATION_RELATION))
            .map(_.getEndNodeId).toList).getOrElse(Nil),
          unlinked = !Option(n.getInRelations).exists(_.asScala.exists(r => StringUtils.equals(r.getRelationType, SEQUENCE_RELATION)))
        )
      }
    }

  private[managers] def fetchRetiredTermKeys(graphId: String, frameworkId: String, categories: Set[String])
                                             (implicit oec: OntologyEngineContext, ec: ExecutionContext): Future[Set[(String, String)]] =
    queryFrameworkNodes(graphId, frameworkId, List("Term"), new Filter("status", SearchConditions.OP_EQUAL, "Retired"), categories).map { nodes =>
      nodes.map { n =>
        val md = n.getMetadata
        TermSheetClassifier.normKey(md.getOrDefault("category", "").asInstanceOf[String], md.getOrDefault("code", "").asInstanceOf[String])
      }.toSet
    }



  private[managers] def fetchAttachedCategories(graphId: String, frameworkId: String)
                                                (implicit oec: OntologyEngineContext, ec: ExecutionContext): Future[Set[String]] = {
    FrameworkManager.getLiveEditNode(graphId, frameworkId).flatMap { fwNode =>
      val categoryInstanceIds: List[String] = Option(fwNode.getOutRelations).map(_.asScala.filter(r =>
        StringUtils.equals(r.getRelationType, SEQUENCE_RELATION) &&
          StringUtils.equalsIgnoreCase(Option(r.getEndNodeObjectType).getOrElse("").replace("Image", ""), "CategoryInstance")
      ).map(_.getEndNodeId.replace(".img", "")).toList.distinct).getOrElse(Nil)
      if (categoryInstanceIds.isEmpty) Future(Set.empty[String])
      else {
        val mc = MetadataCriterion.create(new util.ArrayList[Filter]() {
          {
            add(new Filter(SystemProperties.IL_UNIQUE_ID.name(), SearchConditions.OP_IN, categoryInstanceIds.asJava))
          }
        })
        val criteria = new SearchCriteria {
          {
            addMetadata(mc); setCountQuery(false); setGraphId(graphId)
          }
        }
        oec.graphService.getNodeByUniqueIds(graphId, criteria).map(_.asScala
          .map(_.getMetadata.getOrDefault("code", "").asInstanceOf[String])
          .filter(_.nonEmpty).toSet)
      }
    }
  }

  def bulkValidateTerm(request: Request)(implicit oec: OntologyEngineContext, ec: ExecutionContext): Future[Response] = {
    val frameworkId = request.getRequest.getOrDefault(Constants.FRAMEWORK, "").asInstanceOf[String]
    val graphId = request.getContext.getOrDefault("graph_id", "domain").asInstanceOf[String]
    if (frameworkId.isEmpty) throw new ClientException("ERR_INVALID_FRAMEWORK_ID", "Please provide a valid framework identifier")
    FrameworkManager.assertFrameworkEditable(graphId, frameworkId).flatMap { _ =>
      TermSheetReader.readOrThrow(request) match {
        case TermSheetReader.ParseSuccess(rows, skippedHeaderRows) =>
          fetchAttachedCategories(graphId, frameworkId).flatMap { attachedCategories =>
            fetchActiveTerms(graphId, frameworkId, attachedCategories).flatMap { activeTerms =>
              fetchRetiredTermKeys(graphId, frameworkId, attachedCategories).map { retiredKeys =>
                TermSheetClassifier.buildValidateResponse(TermSheetClassifier.classifyAndValidate(frameworkId, rows, activeTerms, attachedCategories, retiredKeys, skippedHeaderRows))
              }
            }
          }
      }
    }
  }

  def bulkCommitTerm(request: Request)(implicit oec: OntologyEngineContext, ec: ExecutionContext): Future[Response] = {
    val frameworkId = request.getRequest.getOrDefault(Constants.FRAMEWORK, "").asInstanceOf[String]
    val graphId = request.getContext.getOrDefault("graph_id", "domain").asInstanceOf[String]
    if (frameworkId.isEmpty) throw new ClientException("ERR_INVALID_FRAMEWORK_ID", "Please provide a valid framework identifier")
    FrameworkManager.assertFrameworkEditable(graphId, frameworkId).flatMap { _ =>
      TermSheetReader.readOrThrow(request) match {
        case TermSheetReader.ParseSuccess(rows, skippedHeaderRows) =>
          fetchAttachedCategories(graphId, frameworkId).flatMap { attachedCategories =>
            fetchActiveTerms(graphId, frameworkId, attachedCategories).flatMap { activeTerms =>
              fetchRetiredTermKeys(graphId, frameworkId, attachedCategories).flatMap { retiredKeys =>
                val result = TermSheetClassifier.classifyAndValidate(frameworkId, rows, activeTerms, attachedCategories, retiredKeys, skippedHeaderRows)
                if (!result.valid) Future(TermSheetClassifier.buildCommitFailureResponse(result))
                else commitClassification(request, graphId, frameworkId, attachedCategories, result)
              }
            }
          }
      }
    }
  }


  def downloadTerms(request: Request)(implicit oec: OntologyEngineContext, ss: StorageService, ec: ExecutionContext): Future[Response] = {
    val frameworkId = request.getRequest.getOrDefault(Constants.FRAMEWORK, "").asInstanceOf[String]
    val graphId = request.getContext.getOrDefault("graph_id", "domain").asInstanceOf[String]
    if (frameworkId.isEmpty) throw new ClientException("ERR_INVALID_FRAMEWORK_ID", "Please provide a valid framework identifier")
    fetchAttachedCategories(graphId, frameworkId).flatMap { attachedCategories =>
      fetchActiveTerms(graphId, frameworkId, attachedCategories).flatMap { activeTerms =>
        val rows = TermSheetClassifier.buildDownloadRows(activeTerms, attachedCategories)
        val csvFile = buildDownloadCsv(frameworkId, rows)
        try {
          val folder = Platform.getString("cloud_storage.competencyframework.folder", "competencyframework/csv")
          val uploaded = ss.uploadFile(folder, csvFile)
          Future.successful(ResponseHandler.OK.put("fileUrl", uploaded(1))
            .put("ttl", Platform.getString("cloud_storage.upload.url.ttl", "86400")))
        } finally {
          FileUtils.deleteQuietly(csvFile)
        }
      }
    }
  }

  private def buildDownloadCsv(frameworkId: String, rows: List[List[String]]): File = {
    val tempDir = new File(Platform.getString("competencyframework.upload.temp_location", "/tmp/competencyframework"))
    tempDir.mkdirs()
    val file = new File(tempDir, s"$frameworkId-${java.util.UUID.randomUUID()}.csv")
    CsvUtil.writeCsv(file, TermSheetReader.REQUIRED_HEADERS, rows)
  }
}
