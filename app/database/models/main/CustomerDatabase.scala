package database.models.main

import framework.Instant
import framework.PostgresProfile.api.*
import slick.lifted.{ProvenShape, Rep}

object CustomerDatabase {
  enum Status extends Enum[Status] {
    case Creating, Ready, Migrating, Failed
  }
}

case class CustomerDatabase(
  organizationId: String,
  databaseServerId: Option[String],
  databaseName: Option[String],
  status: CustomerDatabase.Status,
  createdAt: Instant
)

case class RichCustomerDatabase(
  base: CustomerDatabase,
  server: Option[DatabaseServer]
)

class CustomerDatabaseTable(tag: Tag) extends Table[CustomerDatabase](tag, Some("main"), "customer_database") {
  def organizationId: Rep[String] = column[String]("organization_id", O.PrimaryKey)
  def databaseServerId: Rep[Option[String]] = column[Option[String]]("database_server_id")
  def databaseName: Rep[Option[String]] = column[Option[String]]("database_name")
  def status: Rep[CustomerDatabase.Status] = column[CustomerDatabase.Status]("status")
  def createdAt: Rep[Instant] = column[Instant]("created_at")

  def * : ProvenShape[CustomerDatabase] = (
    organizationId,
    databaseServerId,
    databaseName,
    status,
    createdAt
  ).<>((CustomerDatabase.apply).tupled, CustomerDatabase.unapply)
}
