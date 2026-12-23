package database.models.main

import framework.Instant
import framework.PostgresProfile.api.*
import slick.lifted.{ProvenShape, Rep}

object UserIdentity {
  enum Provider extends Enum[Provider] {
    case Stripe
  }
}

case class UserIdentity(
  provider: UserIdentity.Provider,
  externalId: String,
  userId: String,
  createdAt: Instant
)

class UserIdentityTable(tag: Tag) extends Table[UserIdentity](tag, Some("main"), "user_identity") {
  def provider: Rep[UserIdentity.Provider] = column[UserIdentity.Provider]("provider")
  def externalId: Rep[String] = column[String]("external_id")
  def userId: Rep[String] = column[String]("user_id")
  def createdAt: Rep[Instant] = column[Instant]("created_at")

  def * : ProvenShape[UserIdentity] = (
    provider,
    externalId,
    userId,
    createdAt
  ).<>((UserIdentity.apply).tupled, UserIdentity.unapply)
}
