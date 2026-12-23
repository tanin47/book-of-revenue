package database.services

import customer.CustomerDatabaseConfigProvider
import database.models.stripe.*
import framework.{BaseDbService, Encryption, Instant, PlayConfig}
import slick.lifted.TableQuery

import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}

@Singleton
class StripeAccountService @Inject() (
  val dbConfigProvider: CustomerDatabaseConfigProvider,
  config: PlayConfig
)(implicit ec: ExecutionContext)
    extends BaseDbService {

  import framework.PostgresProfile.api.*

  private val query: TableQuery[StripeAccountTable] = TableQuery[StripeAccountTable]
  private val credentialQuery: TableQuery[StripeCredentialTable] = TableQuery[StripeCredentialTable]

  def getById(id: String): Future[Option[StripeAccount]] = {
    db.run(query.filter { a => a.id === id }.result).flatMap(hydrate).map(_.headOption)
  }

  def getAll(): Future[Seq[StripeAccount]] = {
    db.run(query.result).flatMap(hydrate)
  }

  private def hydrate(rows: Seq[StripeAccountRow]): Future[Seq[StripeAccount]] = {
    db.run {
      credentialQuery
        .filter(_.stripeAccountId.inSet(rows.map(_.id)))
        .map { c => (c.stripeAccountId, c.liveMode) }
        .result
    }.map { modes =>
      val modeSet = modes.toSet
      rows.map { row =>
        StripeAccount(
          id = row.id,
          name = row.name,
          defaultCurrency = row.defaultCurrency,
          liveModeEnabled = modeSet.contains((row.id, true)),
          testModeEnabled = modeSet.contains((row.id, false))
        )
      }
    }
  }

  /**
   * Upsert the account info, keeping the API key for the mode that is not being updated. For example,
   * when syncing with a test-mode key, the existing live-mode key is preserved and vice versa.
   */
  def upsert(
    id: String,
    name: String,
    defaultCurrency: String,
    isLivemode: Boolean,
    apiKey: String
  ): Future[StripeAccount] = {
    val action = DBIO.seq(
      query.insertOrUpdate(StripeAccountRow(id, name, defaultCurrency)),
      credentialQuery.insertOrUpdate(StripeCredential(
        stripeAccountId = id,
        liveMode = isLivemode,
        `type` = StripeCredential.Type.ApiKey,
        secret = Encryption.encrypt(apiKey, config.ENCRYPTION_KEY),
        refreshSecret = None,
        expiresAt = None,
        createdAt = Instant.now()
      ))
    )

    for {
      _ <- db.run(action.transactionally)
      account <- getById(id)
    } yield {
      account.get
    }
  }

  def removeCredential(id: String, isLivemode: Boolean): Future[Boolean] = {
    val action = for {
      _ <- credentialQuery.filter { c => c.stripeAccountId === id && c.liveMode === isLivemode }.delete
      hasCredential <- credentialQuery.filter(_.stripeAccountId === id).exists.result
      _ <- if (hasCredential) { DBIO.successful(0) } else { query.filter(_.id === id).delete }
    } yield {
      hasCredential
    }

    db.run(action.transactionally)
  }

  def deleteById(id: String): Future[Unit] = {
    db.run {
      DBIO.seq(
        credentialQuery.filter(_.stripeAccountId === id).delete,
        query.filter(_.id === id).delete
      ).transactionally
    }
  }
}
