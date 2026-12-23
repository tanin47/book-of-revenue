package customer

import com.google.inject.{AbstractModule, Guice}
import database.models.main.{CustomerDatabase, RichCustomerDatabase}
import database.services.CustomerDatabaseService
import framework.PlayConfig
import play.api.Logger
import play.api.inject.ApplicationLifecycle
import play.api.libs.ws.WSClient

import java.util.concurrent.ConcurrentHashMap
import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.CollectionHasAsScala

object CustomerRouter {
  private case class Entry(
    customerDatabase: RichCustomerDatabase,
    connection: CustomerDatabaseConfigFactory.Connection,
    services: CustomerServices
  )
}

@Singleton
class CustomerRouter @Inject() (
  customerDatabaseService: CustomerDatabaseService,
  dbConfigFactory: CustomerDatabaseConfigFactory,
  ws: WSClient,
  config: PlayConfig,
  lifecycle: ApplicationLifecycle
)(implicit ec: ExecutionContext) {
  import CustomerRouter.*

  private val logger = Logger(getClass)
  private val entries = new ConcurrentHashMap[String, Entry]()
  private lazy val defaultServices: CustomerServices = makeServices(dbConfigFactory.getDefault())

  lifecycle.addStopHook { () =>
    Future { entries.values().asScala.foreach { entry => close(entry) } }
  }

  def getDefault(): CustomerServices = defaultServices

  def getByOrganizationId(organizationId: String): Future[Option[CustomerServices]] = {
    customerDatabaseService.getByOrganizationId(organizationId).map { customerDatabaseOpt =>
      customerDatabaseOpt
        .filter(_.base.status == CustomerDatabase.Status.Ready)
        .map(resolve)
    }
  }

  def evict(organizationId: String): Unit = {
    Option(entries.remove(organizationId)).foreach(close)
  }

  private def resolve(customerDatabase: RichCustomerDatabase): CustomerServices = {
    entries.compute(customerDatabase.base.organizationId, (organizationId, existing) => {
      if (existing != null && existing.customerDatabase == customerDatabase) {
        existing
      } else {
        val connection = dbConfigFactory.create(customerDatabase)
        val entry = Entry(
          customerDatabase = customerDatabase,
          connection = connection,
          services = if (connection.shared) { defaultServices } else { makeServices(connection) }
        )
        if (existing != null) {
          logger.info(s"The database of $organizationId has changed. Closing the previous connections.")
          close(existing)
        }
        entry
      }
    }).services
  }

  private def close(entry: Entry): Unit = {
    try {
      entry.connection.close()
    } catch { case e: Exception =>
      logger.warn(s"Unable to close the database of ${entry.customerDatabase.base.organizationId}", e)
    }
  }

  private def makeServices(connection: CustomerDatabaseConfigFactory.Connection): CustomerServices = {
    Guice
      .createInjector(new AbstractModule {
        override def configure(): Unit = {
          bind(classOf[CustomerDatabaseConfigProvider]).toInstance(new FixedCustomerDatabaseConfigProvider(connection.dbConfig))
          bind(classOf[PlayConfig]).toInstance(config)
          bind(classOf[WSClient]).toInstance(ws)
          bind(classOf[ExecutionContext]).toInstance(ec)
        }
      })
      .getInstance(classOf[CustomerServices])
  }
}
