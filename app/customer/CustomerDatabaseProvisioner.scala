package customer

import database.models.main.CustomerDatabase
import database.services.{CustomerDatabaseService, OrganizationService}
import framework.Instant
import play.api.Logger
import slick.jdbc.JdbcProfile

import java.time.temporal.ChronoUnit
import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future, blocking}

object CustomerDatabaseProvisioner {
  private val DatabaseNamePrefix = "bor_customer_"
  private val AbandonedAfterMinutes = 30L

  def makeDatabaseName(organizationId: String): String = {
    DatabaseNamePrefix + organizationId.stripPrefix("organization-").replace("-", "")
  }
}

@Singleton
class CustomerDatabaseProvisioner @Inject() (
  dbConfigFactory: CustomerDatabaseConfigFactory,
  migrator: CustomerDatabaseMigrator,
  customerRouter: CustomerRouter,
  customerDatabaseService: CustomerDatabaseService,
  organizationService: OrganizationService
)(implicit ec: ExecutionContext) {
  import CustomerDatabaseProvisioner.*
  import framework.PostgresProfile.api.*

  private val logger = Logger(getClass)

  private def serverDb: JdbcProfile#Backend#Database = dbConfigFactory.getDefault().dbConfig.db

  def provision(organizationId: String): Future[CustomerServices] = {
    for {
      customerDatabase <- customerDatabaseService.getByOrganizationId(organizationId).map(_.get)
      databaseName = getDatabaseName(customerDatabase.base)
      _ <- serverDb.run(sqlu"""CREATE DATABASE "#$databaseName"""")
      _ <- serverDb.run(sqlu"""REVOKE ALL ON DATABASE "#$databaseName" FROM PUBLIC""")
      _ <- Future(blocking { migrator.migrate(customerDatabase) })
      _ <- customerDatabaseService.updateStatus(organizationId, CustomerDatabase.Status.Ready)
      services <- customerRouter.getByOrganizationId(organizationId).map(_.get)
    } yield {
      services
    }
  }

  def discard(organizationId: String): Future[Unit] = {
    for {
      customerDatabase <- customerDatabaseService.getByOrganizationId(organizationId).map(_.get)
      databaseName = getDatabaseName(customerDatabase.base)
      _ = customerRouter.evict(organizationId)
      _ <- serverDb.run(sqlu"""DROP DATABASE IF EXISTS "#$databaseName" WITH (FORCE)""").recover { case e: Exception =>
        logger.error(s"Unable to drop the unfinished database $databaseName", e)
        0
      }
      _ <- organizationService.deleteWithMembers(organizationId)
    } yield {
      ()
    }
  }

  def discardAbandoned(): Future[Unit] = {
    val cutoff = Instant.now().minus(AbandonedAfterMinutes, ChronoUnit.MINUTES)

    customerDatabaseService.getAll().flatMap { customerDatabases =>
      customerDatabases
        .map(_.base)
        .filter { d => d.status == CustomerDatabase.Status.Creating && d.createdAt.isBefore(cutoff) }
        .foldLeft(Future.successful(())) { case (previous, customerDatabase) =>
          previous.flatMap { _ =>
            logger.info(s"Discarding the abandoned registration of ${customerDatabase.organizationId}")
            discard(customerDatabase.organizationId)
          }
        }
    }
  }

  private def getDatabaseName(customerDatabase: CustomerDatabase): String = {
    val expected = makeDatabaseName(customerDatabase.organizationId)
    CustomerDatabaseConfigFactory.validateDatabaseName(expected)

    if (customerDatabase.databaseServerId.isDefined || !customerDatabase.databaseName.contains(expected)) {
      throw new IllegalStateException(s"The database of ${customerDatabase.organizationId} isn't managed by the provisioner.")
    }

    expected
  }
}
