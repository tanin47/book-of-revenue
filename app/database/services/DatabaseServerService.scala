package database.services

import database.models.main.{DatabaseServer, DatabaseServerTable}
import framework.{BaseDbService, Encryption, Instant, PlayConfig}
import play.api.db.slick.DatabaseConfigProvider
import slick.lifted.TableQuery

import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}

object DatabaseServerService {
  case class CreateData(
    host: String,
    port: Int,
    username: String,
    password: String
  )
}

@Singleton
class DatabaseServerService @Inject() (
  val dbConfigProvider: DatabaseConfigProvider,
  config: PlayConfig
)(implicit ec: ExecutionContext)
    extends BaseDbService {

  import DatabaseServerService.*
  import framework.PostgresProfile.api.*

  private val query: TableQuery[DatabaseServerTable] = TableQuery[DatabaseServerTable]

  def create(data: CreateData): Future[DatabaseServer] = {
    val entity = DatabaseServer(
      id = "",
      host = data.host,
      port = data.port,
      username = data.username,
      encryptedPassword = Encryption.encrypt(data.password, config.ENCRYPTION_KEY),
      createdAt = Instant.now()
    )

    db
      .run { (query returning query.map(_.id)) += entity }
      .map { id => entity.copy(id = id) }
  }

  def getPassword(server: DatabaseServer): String = {
    Encryption.decrypt(server.encryptedPassword, config.ENCRYPTION_KEY)
  }
}
