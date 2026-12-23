package database.models.main

import framework.PostgresProfile.api.*
import framework.{Instant, Jsonable}
import play.api.libs.json.{JsObject, Json}
import slick.lifted.{ProvenShape, Rep}

case class Organization(
  id: String,
  name: String,
  createdAt: Instant
) extends Jsonable {
  def toJson(): JsObject = Json.obj(
    "id" -> id,
    "name" -> name
  )
}

class OrganizationTable(tag: Tag) extends Table[Organization](tag, Some("main"), "organization") {
  def id: Rep[String] = column[String]("id", O.PrimaryKey, O.AutoInc)
  def name: Rep[String] = column[String]("name")
  def createdAt: Rep[Instant] = column[Instant]("created_at")

  def * : ProvenShape[Organization] = (
    id,
    name,
    createdAt
  ).<>((Organization.apply).tupled, Organization.unapply)
}
