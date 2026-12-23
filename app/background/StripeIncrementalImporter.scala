package background

import customer.CustomerServices
import database.models.stripe.StripeImporterJob
import database.services.*
import framework.Helpers.await
import play.api.Logger
import services.StripeService

import java.util.concurrent.Executors
import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, ExecutionContextExecutor, Future}

case class StripeIncrementalImporterRequest(var organizationId: String = "") extends CustomerJobRequest {
  def this() = this("")

  def runWith(services: CustomerServices): Unit = services.get[StripeIncrementalImporter].run(this)
}


object StripeIncrementalImporter {
  def main(args: Array[String]): Unit = {
    CustomerJobRunner.runForDev(StripeIncrementalImporterRequest())
  }
}

@Singleton
class StripeIncrementalImporter @Inject() (
  val stripeService: StripeService,
  val stripeCredentialService: StripeCredentialService,
  val rawStripeObjectService: RawStripeObjectService,
  val stripeImporterJobService: StripeImporterJobService,
  val stripeImporterJobCursorService: StripeImporterJobCursorService,
  trackedExceptionService: TrackedExceptionService,
)(implicit ec: ExecutionContext)
  extends BaseJobRequestHandler[StripeIncrementalImporterRequest](trackedExceptionService) with StripeBaseImporter {
  private val logger = Logger(getClass)

  def run2(req: StripeIncrementalImporterRequest): Unit = {
    await(stripeCredentialService.getAllAccess()).foreach { access =>
      importData(access.stripeAccountId, access.apiKey, liveMode = access.liveMode)
    }
  }

  def importData(accountId: String, apiKey: String, liveMode: Boolean): Unit = {
    val job = await(stripeImporterJobService.getActive(StripeImporterJob.JobType.Batch, accountId, liveMode)) match {
      case Some(job) => job
      case None => await(stripeImporterJobService.create(StripeImporterJob.JobType.Batch, accountId, liveMode))
    }

    val executors = Executors.newFixedThreadPool(2)
    try {
      implicit val ec: ExecutionContextExecutor = ExecutionContext.fromExecutor(executors)

      val _ = await(Future.sequence(Seq(
        Future {
          importAll(job, "balance_transaction") { (startingAfter, endingBefore) => await(stripeService.listBalanceTransactions(apiKey, startingAfter, endingBefore)) }
        },
        //      Future(importCustomerOwnedObjects(job, apiKey))
      )))
    } finally {
      executors.shutdown()
    }
  }

  // This loops through every customer. It would take too many API calls.
//  private def importCustomerOwnedObjects(job: StripeImporterJob, apiKey: String): Unit = {
//    var maxCustomerId: Option[String] = None
//    var done = false
//    val executors = Executors.newFixedThreadPool(100)
//
//    try {
//      implicit val ec: ExecutionContextExecutor = ExecutionContext.fromExecutor(executors)
//      executors.shutdown()
//
//      while (!done) {
//        val customers = await(rawStripeObjectService.getObjects(job.stripeAccountId, job.liveMode, "customer", maxCustomerId))
//        val _ = await(Future.sequence(customers.map { customer =>
//          Future {
//            val json = Json.parse(customer.rawJson).as[JsObject]
//            val customerId = (json \ "id").as[String]
//            importAll(job, "customer_balance_transaction", Some(customerId)) { (startingAfter, endingBefore) =>
//              await(stripeService.listCustomerBalanceTransactions(apiKey, customerId, startingAfter, endingBefore))
//            }
//          }
//        }))
//
//        maxCustomerId = customers.lastOption.map(_.id)
//        done = maxCustomerId.isEmpty
//      }
//    } finally {
//      executors.shutdown()
//    }
//  }
}
