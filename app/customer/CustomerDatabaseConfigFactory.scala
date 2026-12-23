package customer

import com.typesafe.config.{Config, ConfigValueFactory}
import database.models.main.{DatabaseServer, RichCustomerDatabase}
import database.services.DatabaseServerService
import play.api.Configuration
import play.api.db.slick.{DbName, SlickApi}
import slick.basic.DatabaseConfig
import slick.jdbc.JdbcProfile

import javax.inject.{Inject, Singleton}

object CustomerDatabaseConfigFactory {
  private val UrlPattern = "^(.*@[^/]+/)([^?\\s]+)(\\?.*)?$".r
  private val DatabaseNamePattern = "^[a-z][a-z0-9_]{0,62}$".r

  case class Connection(dbConfig: DatabaseConfig[JdbcProfile], shared: Boolean) {
    def close(): Unit = if (!shared) { dbConfig.db.close() }
  }

  def parseDatabaseName(url: String): String = url match {
    case UrlPattern(_, name, _) => name
    case _ => throw new IllegalArgumentException("The database URL must follow the format: postgres://USER:PASSWORD@HOST:PORT/DATABASE_NAME")
  }

  def replaceDatabaseName(url: String, databaseName: String): String = url match {
    case UrlPattern(prefix, _, query) => s"$prefix$databaseName${Option(query).getOrElse("")}"
    case _ => throw new IllegalArgumentException("The database URL must follow the format: postgres://USER:PASSWORD@HOST:PORT/DATABASE_NAME")
  }
}

@Singleton
class CustomerDatabaseConfigFactory @Inject() (
  slickApi: SlickApi,
  configuration: Configuration,
  databaseServerService: DatabaseServerService
) {
  import CustomerDatabaseConfigFactory.*

  private val defaultUrl = configuration.get[String]("slick.dbs.default.db.properties.url")
  private val mainUrl = configuration.get[String]("slick.dbs.main.db.properties.url")

  def getDefault(): Connection = {
    Connection(slickApi.dbConfig[JdbcProfile](DbName("default")), shared = true)
  }

  def create(customerDatabase: RichCustomerDatabase): Connection = {
    (customerDatabase.server, customerDatabase.base.databaseName) match {
      case (None, None) => getDefault()
      case (None, Some(databaseName)) =>
        validateDatabaseName(databaseName)
        if (databaseName == parseDatabaseName(defaultUrl) || databaseName == parseDatabaseName(mainUrl)) {
          throw new IllegalStateException(s"The organization ${customerDatabase.base.organizationId} must not use the reserved database $databaseName.")
        }
        open(
          customerDatabase,
          getBaseConfig().withValue("db.properties.url", ConfigValueFactory.fromAnyRef(replaceDatabaseName(defaultUrl, databaseName)))
        )
      case (Some(server), Some(databaseName)) =>
        validateDatabaseName(databaseName)
        open(customerDatabase, makeServerConfig(server, databaseName))
      case (Some(_), None) =>
        throw new IllegalStateException(s"The organization ${customerDatabase.base.organizationId} has a database server but no database name.")
    }
  }

  private def makeServerConfig(server: DatabaseServer, databaseName: String): Config = {
    Seq(
      "db.driver" -> "org.postgresql.Driver",
      "db.url" -> s"jdbc:postgresql://${server.host}:${server.port}/$databaseName?sslmode=require",
      "db.user" -> server.username,
      "db.password" -> databaseServerService.getPassword(server)
    ).foldLeft(getBaseConfig().withoutPath("db.dataSourceClass").withoutPath("db.properties")) { case (config, (key, value)) =>
      config.withValue(key, ConfigValueFactory.fromAnyRef(value))
    }
  }

  private def getBaseConfig(): Config = {
    configuration.get[Config]("slick.dbs.default")
      .withValue("db.minConnections", ConfigValueFactory.fromAnyRef(0))
      .withValue("db.idleTimeout", ConfigValueFactory.fromAnyRef(60000))
  }

  private def open(customerDatabase: RichCustomerDatabase, config: Config): Connection = {
    Connection(
      DatabaseConfig.forConfig[JdbcProfile](
        path = "",
        config = config.withValue("db.poolName", ConfigValueFactory.fromAnyRef(s"${customerDatabase.base.organizationId}.db"))
      ),
      shared = false
    )
  }

  private def validateDatabaseName(databaseName: String): Unit = {
    if (!DatabaseNamePattern.matches(databaseName)) {
      throw new IllegalArgumentException(s"The database name is invalid: $databaseName")
    }
  }
}
