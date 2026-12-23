package database.models.stripe

import framework.Jsonable
import framework.PostgresProfile.api.*
import play.api.libs.json.{JsObject, Json}
import slick.lifted.{ProvenShape, Rep}

case class StripeAccount(
  id: String,
  name: String,
  defaultCurrency: String,
  liveModeEnabled: Boolean,
  testModeEnabled: Boolean
) extends Jsonable {
  def toJson(): JsObject = Json.obj(
    "id" -> id,
    "name" -> name,
    "defaultCurrency" -> defaultCurrency,
    "liveModeEnabled" -> liveModeEnabled,
    "testModeEnabled" -> testModeEnabled
  )
}

case class StripeAccountRow(
  id: String,
  name: String,
  defaultCurrency: String
)

class StripeAccountTable(tag: Tag) extends Table[StripeAccountRow](tag, Some("stripe"), "account") {
  def id: Rep[String] = column[String]("id", O.PrimaryKey)
  def name: Rep[String] = column[String]("name")
  def defaultCurrency: Rep[String] = column[String]("default_currency")

  def * : ProvenShape[StripeAccountRow] = (
    id,
    name,
    defaultCurrency
  ).<>(StripeAccountRow.apply.tupled, StripeAccountRow.unapply)
}
