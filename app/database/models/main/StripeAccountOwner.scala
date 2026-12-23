package database.models.main

import framework.Instant
import framework.PostgresProfile.api.*
import slick.lifted.{ProvenShape, Rep}

case class StripeAccountOwner(
  stripeAccountId: String,
  organizationId: String,
  createdAt: Instant
)

class StripeAccountOwnerTable(tag: Tag) extends Table[StripeAccountOwner](tag, Some("main"), "stripe_account_owner") {
  def stripeAccountId: Rep[String] = column[String]("stripe_account_id", O.PrimaryKey)
  def organizationId: Rep[String] = column[String]("organization_id")
  def createdAt: Rep[Instant] = column[Instant]("created_at")

  def * : ProvenShape[StripeAccountOwner] = (
    stripeAccountId,
    organizationId,
    createdAt
  ).<>((StripeAccountOwner.apply).tupled, StripeAccountOwner.unapply)
}
