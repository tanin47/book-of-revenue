package customer

import play.api.db.slick.DatabaseConfigProvider
import slick.basic.{BasicProfile, DatabaseConfig}

trait CustomerDatabaseConfigProvider extends DatabaseConfigProvider

class FixedCustomerDatabaseConfigProvider(dbConfig: => DatabaseConfig[?]) extends CustomerDatabaseConfigProvider {
  private lazy val value = dbConfig

  def get[P <: BasicProfile]: DatabaseConfig[P] = value.asInstanceOf[DatabaseConfig[P]]
}
