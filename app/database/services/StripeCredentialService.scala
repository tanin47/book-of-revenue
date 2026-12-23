package database.services

import customer.CustomerDatabaseConfigProvider
import database.models.stripe.StripeCredentialTable
import framework.{BaseDbService, Encryption, PlayConfig}
import slick.lifted.TableQuery

import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}

object StripeCredentialService {
  case class StripeAccess(
    stripeAccountId: String,
    liveMode: Boolean,
    apiKey: String
  )
}

@Singleton
class StripeCredentialService @Inject() (
  val dbConfigProvider: CustomerDatabaseConfigProvider,
  config: PlayConfig
)(implicit ec: ExecutionContext)
    extends BaseDbService {

  import StripeCredentialService.*
  import framework.PostgresProfile.api.*

  private val query: TableQuery[StripeCredentialTable] = TableQuery[StripeCredentialTable]

  def getAllAccess(): Future[Seq[StripeAccess]] = {
    db
      .run { query.sortBy { q => (q.stripeAccountId, q.liveMode.desc) }.result }
      .map(_.map { credential =>
        StripeAccess(
          stripeAccountId = credential.stripeAccountId,
          liveMode = credential.liveMode,
          apiKey = Encryption.decrypt(credential.secret, config.ENCRYPTION_KEY)
        )
      })
  }
}
