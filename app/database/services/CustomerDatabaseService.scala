package database.services

import database.models.main.*
import framework.BaseDbService
import play.api.db.slick.DatabaseConfigProvider
import slick.lifted.TableQuery

import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}

@Singleton
class CustomerDatabaseService @Inject() (
  val dbConfigProvider: DatabaseConfigProvider
)(implicit ec: ExecutionContext)
    extends BaseDbService {

  import framework.PostgresProfile.api.*

  private val query: TableQuery[CustomerDatabaseTable] = TableQuery[CustomerDatabaseTable]
  private val serverQuery: TableQuery[DatabaseServerTable] = TableQuery[DatabaseServerTable]

  def getByOrganizationId(organizationId: String): Future[Option[RichCustomerDatabase]] = {
    db.run {
      query
        .filter(_.organizationId === organizationId)
        .joinLeft(serverQuery).on(_.databaseServerId === _.id)
        .result
        .headOption
    }
      .map(_.map { case (base, server) => RichCustomerDatabase(base, server) })
  }

  def getAll(): Future[Seq[RichCustomerDatabase]] = {
    db.run {
      query
        .joinLeft(serverQuery).on(_.databaseServerId === _.id)
        .sortBy { case (base, _) => base.createdAt }
        .result
    }
      .map(_.map { case (base, server) => RichCustomerDatabase(base, server) })
  }

  def updateStatus(organizationId: String, status: CustomerDatabase.Status): Future[Unit] = {
    db
      .run { query.filter(_.organizationId === organizationId).map(_.status).update(status) }
      .map { _ => () }
  }

  def getAllOrganizationIds(): Future[Seq[String]] = {
    db.run {
      query.sortBy(_.createdAt).map(_.organizationId).result
    }
  }
}
