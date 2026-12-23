package customer

import base.Base
import database.models.main.{CustomerDatabase, CustomerDatabaseTable}
import database.services.{CouponService, StripeAccountOwnerService, StripeCredentialService}
import slick.lifted.TableQuery

class CustomerRouterSpec extends Base {
  import framework.PostgresProfile.api.*

  private val secondDatabaseName = "bor_test_second_customer"

  private def dropSecondDatabase(): Unit = {
    val _ = await(dbConfig.db.run { sqlu"DROP DATABASE IF EXISTS #$secondDatabaseName WITH (FORCE)" })
  }

  private def getServices(organizationId: String): CustomerServices = {
    await(customerRouter.getByOrganizationId(organizationId)).get
  }

  private def createCoupon(services: CustomerServices, amountOff: Long): Unit = {
    val _ = await(services.get[CouponService].create(CouponService.CreateData(
      stripeAccountId = "acct_same",
      liveMode = true,
      id = "WELCOME10",
      amountOff = Some(amountOff),
      currency = Some("usd"),
      percentOff = None
    )))
  }

  before {
    dropSecondDatabase()
    val _ = await(dbConfig.db.run { sqlu"CREATE DATABASE #$secondDatabaseName" })
  }

  after {
    dropSecondDatabase()
  }

  it("keeps identical Stripe IDs separate between two organizations") {
    val (first, firstUser) = makeOrganization()
    val (second, secondUser) = makeOrganization(databaseName = Some(secondDatabaseName))
    val firstServices = getServices(first.id)
    val secondServices = getServices(second.id)

    await(secondServices.get[CouponService].dbConfigProvider.get[slick.jdbc.JdbcProfile].db.run {
      DBIO.seq(
        sqlu"CREATE SCHEMA stripe",
        sqlu"""CREATE TABLE stripe.coupon (
          stripe_account_id TEXT NOT NULL,
          live_mode BOOLEAN NOT NULL,
          id TEXT PRIMARY KEY,
          amount_off BIGINT,
          currency TEXT,
          percent_off DOUBLE PRECISION
        )"""
      )
    })

    createCoupon(firstServices, 100L)
    createCoupon(secondServices, 200L)

    await(firstServices.get[CouponService].getAll()).map(_.amountOff) should be(Seq(Some(100L)))
    await(secondServices.get[CouponService].getAll()).map(_.amountOff) should be(Seq(Some(200L)))

    await(organizationService.getByUserId(firstUser.id)).map(_.id) should be(Some(first.id))
    await(organizationService.getByUserId(secondUser.id)).map(_.id) should be(Some(second.id))
  }

  it("does not serve a database that is not ready") {
    val (organization, _) = makeOrganization()
    val _ = await(dbConfig.db.run {
      TableQuery[CustomerDatabaseTable]
        .filter(_.organizationId === organization.id)
        .map(_.status)
        .update(CustomerDatabase.Status.Migrating)
    })

    await(customerRouter.getByOrganizationId(organization.id)) should be(None)
  }

  it("refuses to use the main database as a customer's named database") {
    val (organization, _) = makeOrganization(databaseName = Some("bor_test"))

    intercept[IllegalStateException] {
      await(customerRouter.getByOrganizationId(organization.id))
    }
  }

  it("allows only one organization to own a Stripe account until it is released") {
    val (first, _) = makeOrganization()
    val (second, _) = makeOrganization(databaseName = Some(secondDatabaseName))

    await(stripeAccountOwnerService.claim("acct_shared", first.id))
    await(stripeAccountOwnerService.claim("acct_shared", first.id))
    intercept[StripeAccountOwnerService.OwnedByAnotherOrganizationException.type] {
      await(stripeAccountOwnerService.claim("acct_shared", second.id))
    }

    await(stripeAccountOwnerService.release("acct_shared", second.id))
    await(stripeAccountOwnerService.getOrganizationId("acct_shared")) should be(Some(first.id))

    await(stripeAccountOwnerService.release("acct_shared", first.id))
    await(stripeAccountOwnerService.claim("acct_shared", second.id))
    await(stripeAccountOwnerService.getOrganizationId("acct_shared")) should be(Some(second.id))
  }

  it("stores the Stripe API key encrypted") {
    val account = makeStripeAccount(id = "acct_encrypted", apiKey = "sk_live_secret")
    val service = customerServices.get[StripeCredentialService]
    val secret = await(dbConfig.db.run {
      sql"SELECT secret FROM stripe.credential WHERE stripe_account_id = ${account.id}".as[String].head
    })

    secret should startWith("v1:")
    await(service.getAllAccess()).find(_.stripeAccountId == account.id).get.apiKey should be("sk_live_secret")
  }

  it("replaces only the database name in a URL") {
    CustomerDatabaseConfigFactory.replaceDatabaseName("postgres://user:pa/ss@host:5432/old?sslmode=require", "acme") should be(
      "postgres://user:pa/ss@host:5432/acme?sslmode=require"
    )
  }
}
