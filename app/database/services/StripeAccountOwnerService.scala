package database.services

import database.models.main.{StripeAccountOwner, StripeAccountOwnerTable}
import framework.{BaseDbService, Instant}
import org.postgresql.util.PSQLException
import play.api.db.slick.DatabaseConfigProvider
import slick.lifted.TableQuery

import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}

object StripeAccountOwnerService {
  case object OwnedByAnotherOrganizationException extends Exception
}

@Singleton
class StripeAccountOwnerService @Inject() (
  val dbConfigProvider: DatabaseConfigProvider
)(implicit ec: ExecutionContext)
    extends BaseDbService {

  import StripeAccountOwnerService.*
  import framework.PostgresProfile.api.*

  private val query: TableQuery[StripeAccountOwnerTable] = TableQuery[StripeAccountOwnerTable]

  def claim(stripeAccountId: String, organizationId: String): Future[Unit] = {
    db
      .run { query += StripeAccountOwner(stripeAccountId, organizationId, Instant.now()) }
      .map { _ => () }
      .recoverWith {
        case e: PSQLException if matchUniqueConstraintException(e, "stripe_account_owner_pkey") =>
          getOrganizationId(stripeAccountId).map { ownerId =>
            if (!ownerId.contains(organizationId)) { throw OwnedByAnotherOrganizationException }
          }
      }
  }

  def release(stripeAccountId: String, organizationId: String): Future[Unit] = {
    db
      .run { query.filter { q => q.stripeAccountId === stripeAccountId && q.organizationId === organizationId }.delete }
      .map { _ => () }
  }

  def getOrganizationId(stripeAccountId: String): Future[Option[String]] = {
    db.run {
      query.filter(_.stripeAccountId === stripeAccountId).map(_.organizationId).result.headOption
    }
  }
}
