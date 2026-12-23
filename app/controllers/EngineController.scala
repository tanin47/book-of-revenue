package controllers

import background.*
import database.services.{RawStripeObjectService, TrackedExceptionService, TransactionService}
import framework.{BaseController, ControllerComponents, Helpers, PlayConfig}
import org.jobrunr.jobs.states.StateName
import org.jobrunr.scheduling.JobRequestScheduler
import org.jobrunr.storage.{Paging, StorageProvider}
import play.api.libs.json.{JsValue, Json}
import play.api.mvc.{Action, AnyContent}

import javax.inject.*
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.ListHasAsScala


@Singleton
class EngineController @Inject() (
  storageProvider: StorageProvider,
  config: PlayConfig,
  cc: ControllerComponents,
  jobScheduler: JobRequestScheduler
)(implicit ec: ExecutionContext) extends BaseController(cc) {

  def index(): Action[AnyContent] = authenticated() { implicit req =>
    Future(Ok(views.html.dashboard.engine()))
  }

  def run(): Action[JsValue] = authenticated(parse.json) { implicit req =>
    Helpers.queueBootstrapJobs(jobScheduler, req.organization.id)
    Future(Ok(Json.obj()))
  }

  def load(): Action[JsValue] = authenticated(parse.json) { implicit req =>
    for {
      importerStats <- req.customer.rawStripeObjectService.getStats(req.stripeAccountId, req.liveMode, onlyProcessed = false)
      transformerStats <- req.customer.rawStripeObjectService.getStats(req.stripeAccountId, req.liveMode, onlyProcessed = true)
      transactionStats <- req.customer.transactionService.getStats(req.stripeAccountId, req.liveMode)
      recentTransactions <- req.customer.transactionService.getAllListable(req.stripeAccountId, req.liveMode, 0, 5)
      recentExceptions <- req.customer.trackedExceptionService.getAll(5)
    } yield {
      val runningRequests = storageProvider
        .getJobList(StateName.PROCESSING, Paging.AmountBasedList.ascOnCreatedAt(100))
        .asScala
        .flatMap(_.getJobDetails.getJobParameters.asScala)
        .map(_.getObject)
        .collect { case request: CustomerJobRequest if request.organizationIdOpt.forall(_ == req.organization.id) => request.getClass }
        .toSet[Class[?]]
      Ok(Json.obj(
        "stages" -> Json.obj(
          "importer" -> Json.obj(
            "count" -> importerStats.count,
            "latestUpdatedAt" -> importerStats.maxUpdatedAt.map(_.toEpochMilli),
            "isRunning" -> (
              runningRequests.contains(classOf[StripeImporterRequest]) ||
                runningRequests.contains(classOf[StripeEventImporterRequest])
            ),
          ),
          "transformer" -> Json.obj(
            "count" -> transformerStats.count,
            "latestUpdatedAt" -> transformerStats.maxUpdatedAt.map(_.toEpochMilli),
            "isRunning" -> (
              runningRequests.contains(classOf[StripeNormalizerRequest]) ||
                runningRequests.contains(classOf[StripeMeterEventSummaryImporterRequest])
            )
          ),
          "processor" -> Json.obj(
            "count" -> transactionStats.count,
            "latestUpdatedAt" -> transactionStats.maxUpdatedAt.map(_.toEpochMilli),
            "isRunning" -> runningRequests.contains(classOf[ProcessTransactionWorkerRequest]),
          )
        ),
        "recentTransactions" -> recentTransactions.map(_.toJson()),
        "recentExceptions" -> recentExceptions.map(_.toJson())
      ))
    }
  }
}
