package background

import customer.{CustomerRouter, CustomerServices}
import database.services.CustomerDatabaseService
import framework.Helpers.await
import org.jobrunr.jobs.lambdas.{JobRequest, JobRequestHandler}
import play.api.Logger
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.{Environment, Mode, Play}

import javax.inject.{Inject, Singleton}

/**
 * A job that runs against customers' databases. An empty `organizationId` means every organization.
 *
 * The subclasses must have a no-arg constructor because JobRunr needs it for deserialization.
 */
trait CustomerJobRequest extends JobRequest {
  def organizationId: String
  def runWith(services: CustomerServices): Unit

  final def organizationIdOpt: Option[String] = Option(organizationId).filter(_.nonEmpty)
  final def getJobRequestHandler(): Class[CustomerJobRunner] = classOf[CustomerJobRunner]
}

object CustomerJobRunner {
  def runForDev(request: CustomerJobRequest): Unit = {
    val app = GuiceApplicationBuilder(Environment.simple(mode = Mode.Dev)).build()

    Play.start(app)
    app.injector.instanceOf[CustomerJobRunner].run(request)
  }
}

@Singleton
class CustomerJobRunner @Inject() (
  customerRouter: CustomerRouter,
  customerDatabaseService: CustomerDatabaseService
) extends JobRequestHandler[CustomerJobRequest] {
  private val logger = Logger(getClass)

  override def run(request: CustomerJobRequest): Unit = {
    val organizationIds = request.organizationIdOpt match {
      case Some(organizationId) => Seq(organizationId)
      case None => await(customerDatabaseService.getAllOrganizationIds())
    }

    val failures = organizationIds.flatMap { organizationId =>
      try {
        await(customerRouter.getByOrganizationId(organizationId)) match {
          case Some(services) => request.runWith(services)
          case None => logger.warn(s"Skipping ${request.getClass.getSimpleName} because the database of $organizationId is not ready")
        }
        None
      } catch { case e: Exception =>
        logger.error(s"${request.getClass.getSimpleName} failed for $organizationId", e)
        Some(e)
      }
    }

    failures.headOption.foreach { e => throw e }
  }
}
