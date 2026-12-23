package customer

import database.models.main.{CustomerDatabase, RichCustomerDatabase}
import database.services.CustomerDatabaseService
import framework.Helpers.await
import play.api.db.Database
import play.api.db.evolutions.{DatabaseEvolutions, DownScript, EvolutionsReader}
import play.api.db.slick.evolutions.SlickDBApi
import play.api.db.slick.{DbName, SlickApi}
import play.api.{Environment, Logger, Mode}
import slick.basic.{BasicProfile, DatabaseConfig}
import slick.jdbc.JdbcProfile

import javax.inject.{Inject, Singleton}

object CustomerDatabaseMigrator {
  private val EvolutionsName = "default"
  private val AdvisoryLockId = 7203845L

  private class SingleSlickApi(config: DatabaseConfig[JdbcProfile]) extends SlickApi {
    def dbConfigs[P <: BasicProfile](): Seq[(DbName, DatabaseConfig[P])] = Seq((DbName(EvolutionsName), dbConfig[P](DbName(EvolutionsName))))
    def dbConfig[P <: BasicProfile](name: DbName): DatabaseConfig[P] = config.asInstanceOf[DatabaseConfig[P]]
  }
}

@Singleton
class CustomerDatabaseMigrator @Inject() (
  dbConfigFactory: CustomerDatabaseConfigFactory,
  customerDatabaseService: CustomerDatabaseService,
  evolutionsReader: EvolutionsReader,
  environment: Environment
) {
  import CustomerDatabaseMigrator.*

  private val logger = Logger(getClass)

  def migrateAll(): Unit = {
    await(customerDatabaseService.getAll())
      .filter { d => d.base.databaseName.isDefined && d.base.status != CustomerDatabase.Status.Creating }
      .foreach { customerDatabase =>
        val organizationId = customerDatabase.base.organizationId
        def updateStatus(status: CustomerDatabase.Status): Unit = await(customerDatabaseService.updateStatus(organizationId, status))

        try {
          migrate(customerDatabase, beforeApplying = () => updateStatus(CustomerDatabase.Status.Migrating))
          updateStatus(CustomerDatabase.Status.Ready)
        } catch { case e: Exception =>
          logger.error(s"Unable to migrate the database of $organizationId", e)
          updateStatus(CustomerDatabase.Status.Failed)
        }
      }
  }

  def migrate(customerDatabase: RichCustomerDatabase, beforeApplying: () => Unit = () => ()): Unit = {
    val connection = dbConfigFactory.create(customerDatabase)

    try {
      val database = SlickDBApi(new SingleSlickApi(connection.dbConfig)).database(EvolutionsName)

      withLock(database) {
        val evolutions = new DatabaseEvolutions(database)
        val scripts = evolutions.scripts(evolutionsReader)

        if (scripts.nonEmpty) {
          if (environment.mode == Mode.Prod && scripts.exists(_.isInstanceOf[DownScript])) {
            throw new IllegalStateException(s"The database of ${customerDatabase.base.organizationId} needs down evolutions, which aren't applied automatically.")
          }

          beforeApplying()
          evolutions.evolve(scripts, autocommit = false)
          logger.info(s"Applied ${scripts.size} evolutions to the database of ${customerDatabase.base.organizationId}")
        }
      }
    } finally {
      connection.close()
    }
  }

  private def withLock(database: Database)(fn: => Unit): Unit = {
    database.withConnection { connection =>
      def execute(sql: String): Unit = {
        val statement = connection.createStatement()
        try { val _ = statement.execute(sql) } finally { statement.close() }
      }

      execute(s"SELECT pg_advisory_lock($AdvisoryLockId)")
      try { fn } finally { execute(s"SELECT pg_advisory_unlock($AdvisoryLockId)") }
    }
  }
}
