package database.services

import database.models.main.*
import framework.{BaseDbService, Instant}
import org.postgresql.util.PSQLException
import play.api.db.slick.DatabaseConfigProvider
import slick.lifted.TableQuery

import java.util.UUID
import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}

object OrganizationService {
  case class CreateData(
    name: String,
    username: String,
    password: String,
    databaseServerId: Option[String],
    databaseName: Option[String],
    stripeAccountId: Option[String],
    id: String = generateId(),
    databaseStatus: CustomerDatabase.Status = CustomerDatabase.Status.Ready
  )

  def generateId(): String = s"organization-${UUID.randomUUID()}"
}

@Singleton
class OrganizationService @Inject() (
  val dbConfigProvider: DatabaseConfigProvider
)(implicit ec: ExecutionContext)
    extends BaseDbService {

  import OrganizationService.*
  import framework.PostgresProfile.api.*

  private val query: TableQuery[OrganizationTable] = TableQuery[OrganizationTable]
  private val membershipQuery: TableQuery[MembershipTable] = TableQuery[MembershipTable]
  private val userQuery: TableQuery[UserTable] = TableQuery[UserTable]
  private val stripeAccountOwnerQuery: TableQuery[StripeAccountOwnerTable] = TableQuery[StripeAccountOwnerTable]
  private val customerDatabaseQuery: TableQuery[CustomerDatabaseTable] = TableQuery[CustomerDatabaseTable]

  def createWithOwner(data: CreateData): Future[(Organization, User)] = {
    val now = Instant.now()
    val organization = Organization(
      id = data.id,
      name = data.name,
      createdAt = now
    )
    val user = User(
      id = "",
      username = Some(data.username),
      hashedPassword = Some(UserService.hashPassword(data.password)),
      createdAt = now
    )

    val action = for {
      userId <- (userQuery returning userQuery.map(_.id)) += user
      _ <- query.forceInsert(organization)
      _ <- membershipQuery += Membership(organization.id, userId, now)
      _ <- customerDatabaseQuery += CustomerDatabase(
        organizationId = organization.id,
        databaseServerId = data.databaseServerId,
        databaseName = data.databaseName,
        status = data.databaseStatus,
        createdAt = now
      )
      _ <- data.stripeAccountId match {
        case Some(stripeAccountId) => stripeAccountOwnerQuery += StripeAccountOwner(stripeAccountId, organization.id, now)
        case None => DBIO.successful(0)
      }
    } yield {
      (organization, user.copy(id = userId))
    }

    db
      .run(action.transactionally)
      .recoverWith {
        case e: PSQLException if matchUniqueConstraintException(e, "user__username") =>
          Future.failed(UserService.UsernameAlreadyExistingException)
        case e: PSQLException if matchUniqueConstraintException(e, "stripe_account_owner_pkey") =>
          Future.failed(StripeAccountOwnerService.OwnedByAnotherOrganizationException)
      }
  }

  def addMember(organizationId: String, userId: String): Future[Unit] = {
    db
      .run { membershipQuery += Membership(organizationId, userId, Instant.now()) }
      .map { _ => () }
  }

  def deleteById(id: String): Future[Unit] = {
    db
      .run {
        DBIO.seq(
          customerDatabaseQuery.filter(_.organizationId === id).delete,
          query.filter(_.id === id).delete
        ).transactionally
      }
  }

  def deleteWithMembers(id: String): Future[Unit] = {
    val memberIds = membershipQuery.filter(_.organizationId === id).map(_.userId)

    db
      .run {
        DBIO.seq(
          userQuery.filter(_.id.in(memberIds)).delete,
          customerDatabaseQuery.filter(_.organizationId === id).delete,
          query.filter(_.id === id).delete
        ).transactionally
      }
  }

  def getByUserId(userId: String): Future[Option[Organization]] = {
    db.run {
      membershipQuery
        .filter(_.userId === userId)
        .join(query).on(_.organizationId === _.id)
        .sortBy { case (membership, organization) => (membership.createdAt, organization.id) }
        .map { case (_, organization) => organization }
        .result
        .headOption
    }
  }
}
