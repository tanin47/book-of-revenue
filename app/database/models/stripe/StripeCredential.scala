package database.models.stripe

import framework.Instant
import framework.PostgresProfile.api.*
import slick.lifted.{PrimaryKey, ProvenShape, Rep}

object StripeCredential {
  enum Type extends Enum[Type] {
    case ApiKey, StripeApp
  }
}

case class StripeCredential(
  stripeAccountId: String,
  liveMode: Boolean,
  `type`: StripeCredential.Type,
  secret: String,
  refreshSecret: Option[String],
  expiresAt: Option[Instant],
  createdAt: Instant
)

class StripeCredentialTable(tag: Tag) extends Table[StripeCredential](tag, Some("stripe"), "credential") {
  def stripeAccountId: Rep[String] = column[String]("stripe_account_id")
  def liveMode: Rep[Boolean] = column[Boolean]("live_mode")
  def `type`: Rep[StripeCredential.Type] = column[StripeCredential.Type]("type")
  def secret: Rep[String] = column[String]("secret")
  def refreshSecret: Rep[Option[String]] = column[Option[String]]("refresh_secret")
  def expiresAt: Rep[Option[Instant]] = column[Option[Instant]]("expires_at")
  def createdAt: Rep[Instant] = column[Instant]("created_at")

  def pk: PrimaryKey = primaryKey("credential_pkey", (stripeAccountId, liveMode))

  def * : ProvenShape[StripeCredential] = (
    stripeAccountId,
    liveMode,
    `type`,
    secret,
    refreshSecret,
    expiresAt,
    createdAt
  ).<>((StripeCredential.apply).tupled, StripeCredential.unapply)
}
