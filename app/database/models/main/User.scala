package database.models.main

import framework.Jsonable
import framework.PostgresProfile.api.*
import play.api.libs.json.{JsObject, Json}
import slick.lifted.{ProvenShape, Rep}

import java.time.Instant

object User {
  enum PreferredLang extends Enum[PreferredLang] {
    case English, Thai, Japanese, German
  }
}

case class User(
  id: String,
  username: Option[String],
  hashedPassword: Option[String],
  createdAt: Instant
) extends Jsonable {
  def toJson(): JsObject = Json.obj(
    "id" -> id,
    "username" -> username,
    "createdAt" -> createdAt.toEpochMilli
  )

}

class UserTable(tag: Tag) extends Table[User](tag, Some("main"), "user") {
  def id: Rep[String] = column[String]("id", O.PrimaryKey, O.AutoInc)
  def username: Rep[Option[String]] = column[Option[String]]("username")
  def hashedPassword: Rep[Option[String]] = column[Option[String]]("hashed_password")
  def createdAt: Rep[Instant] = column[Instant]("created_at")

  def * : ProvenShape[User] = (
    id,
    username,
    hashedPassword,
    createdAt
  ).<>((User.apply).tupled, User.unapply)
}
