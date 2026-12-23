package database.models.main

import framework.Instant
import framework.PostgresProfile.api.*
import slick.lifted.{ProvenShape, Rep}

case class DatabaseServer(
  id: String,
  host: String,
  port: Int,
  username: String,
  encryptedPassword: String,
  createdAt: Instant
)

class DatabaseServerTable(tag: Tag) extends Table[DatabaseServer](tag, Some("main"), "database_server") {
  def id: Rep[String] = column[String]("id", O.PrimaryKey, O.AutoInc)
  def host: Rep[String] = column[String]("host")
  def port: Rep[Int] = column[Int]("port")
  def username: Rep[String] = column[String]("username")
  def encryptedPassword: Rep[String] = column[String]("encrypted_password")
  def createdAt: Rep[Instant] = column[Instant]("created_at")

  def * : ProvenShape[DatabaseServer] = (
    id,
    host,
    port,
    username,
    encryptedPassword,
    createdAt
  ).<>((DatabaseServer.apply).tupled, DatabaseServer.unapply)
}
