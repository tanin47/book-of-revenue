package database.models.main

import framework.Instant
import framework.PostgresProfile.api.*
import slick.lifted.{ProvenShape, Rep}

case class Membership(
  organizationId: String,
  userId: String,
  createdAt: Instant
)

class MembershipTable(tag: Tag) extends Table[Membership](tag, Some("main"), "membership") {
  def organizationId: Rep[String] = column[String]("organization_id")
  def userId: Rep[String] = column[String]("user_id")
  def createdAt: Rep[Instant] = column[Instant]("created_at")

  def * : ProvenShape[Membership] = (
    organizationId,
    userId,
    createdAt
  ).<>((Membership.apply).tupled, Membership.unapply)
}
