package customer

import base.Base
import database.models.main.CustomerDatabase
import database.services.{OrganizationService, StripeCredentialService}
import mockws.MockWSHelpers.Action
import play.api.libs.json.{JsValue, Json}
import play.api.mvc.Results.Ok
import play.api.mvc.Result
import play.api.test.FakeRequest
import play.api.test.Helpers.{GET, POST, contentAsString, defaultAwaitTimeout, route, session, status, writeableOf_AnyContentAsEmpty, writeableOf_AnyContentAsJson}

import java.time.temporal.ChronoUnit
import scala.concurrent.Future

class SaasRegisterSpec extends Base {
  import framework.PostgresProfile.api.*

  override def extraConfig: Map[String, Any] = Map("app.mode" -> "saas")

  private var nextStripeAccountId = ""
  private lazy val migrator = app.injector.instanceOf[CustomerDatabaseMigrator]
  private lazy val provisioner = app.injector.instanceOf[CustomerDatabaseProvisioner]

  private def getCustomerDatabaseNames(): Seq[String] = {
    await(dbConfig.db.run { sql"SELECT datname FROM pg_database WHERE starts_with(datname, 'bor_customer_') ORDER BY datname".as[String] })
  }

  private var existingDatabaseNames = Seq.empty[String]

  private def getNewDatabaseNames(): Seq[String] = getCustomerDatabaseNames().diff(existingDatabaseNames)

  before {
    existingDatabaseNames = getCustomerDatabaseNames()
    ws.addMockedRoutes {
      case (GET, "https://api.stripe.com/v1/account") =>
        Action { _ => Ok(Json.obj("id" -> nextStripeAccountId, "default_currency" -> "usd")) }
      case (GET, "https://api.stripe.com/v1/balance") =>
        Action { _ => Ok(Json.obj("livemode" -> false)) }
    }
  }

  after {
    getNewDatabaseNames().foreach { name =>
      await(customerDatabaseService.getAll()).find(_.base.databaseName.contains(name)).foreach { d => customerRouter.evict(d.base.organizationId) }
      await(dbConfig.db.run { sqlu"""DROP DATABASE IF EXISTS "#$name" WITH (FORCE)""" })
    }
  }

  private def register(username: String, stripeAccountId: String): Future[Result] = {
    nextStripeAccountId = stripeAccountId
    val body: JsValue = Json.obj("username" -> username, "password" -> "1234", "stripeApiKey" -> s"rk_$stripeAccountId")
    route(app, FakeRequest(POST, "/register").withHeaders("Csrf-Token" -> "nocheck", "From-Fetch" -> "true").withJsonBody(body)).get
  }

  it("gives each customer their own organization and database") {
    val first = register("first", "acct_first")
    status(first) should be(200)
    val second = register("second", "acct_second")
    status(second) should be(200)

    getNewDatabaseNames().size should be(2)

    Seq((first, "acct_first"), (second, "acct_second")).foreach { case (result, stripeAccountId) =>
      val userId = session(result).get("user").get
      val organization = await(organizationService.getByUserId(userId)).get
      val customerDatabase = await(customerDatabaseService.getByOrganizationId(organization.id)).get.base
      customerDatabase.status should be(CustomerDatabase.Status.Ready)
      customerDatabase.databaseName should be(Some(CustomerDatabaseProvisioner.makeDatabaseName(organization.id)))

      val services = await(customerRouter.getByOrganizationId(organization.id)).get
      await(services.stripeAccountService.getAll()).map(_.id) should be(Seq(stripeAccountId))
      await(services.get[StripeCredentialService].getAllAccess()).map(_.apiKey) should be(Seq(s"rk_$stripeAccountId"))
    }
  }

  it("refuses a duplicate username or Stripe account without leaving a database behind") {
    status(register("first", "acct_first")) should be(200)

    val sameUsername = register("first", "acct_other")
    status(sameUsername) should be(400)
    contentAsString(sameUsername) should include("The username has previously been registered")

    status(register("other", "acct_first")) should be(400)
    await(userService.getByUsername("other")) should be(None)
    getNewDatabaseNames().size should be(1)
  }

  it("discards an abandoned registration, but not a finished or a recent one") {
    def makeCreating(username: String): String = {
      val id = OrganizationService.generateId()
      await(organizationService.createWithOwner(OrganizationService.CreateData(
        id = id,
        name = username,
        username = username,
        password = "1234",
        databaseServerId = None,
        databaseName = Some(CustomerDatabaseProvisioner.makeDatabaseName(id)),
        databaseStatus = CustomerDatabase.Status.Creating,
        stripeAccountId = Some(s"acct_$username")
      )))
      id
    }

    status(register("finished", "acct_finished")) should be(200)
    val abandonedId = makeCreating("abandoned")
    framework.Instant.mockTimeForTest(framework.Instant.now().plus(31, ChronoUnit.MINUTES))
    val recentId = makeCreating("recent")

    await(provisioner.discardAbandoned())

    await(customerDatabaseService.getByOrganizationId(abandonedId)) should be(None)
    await(userService.getByUsername("abandoned")) should be(None)
    await(stripeAccountOwnerService.getOrganizationId("acct_abandoned")) should be(None)
    await(customerDatabaseService.getByOrganizationId(recentId)).isDefined should be(true)
    await(userService.getByUsername("finished")).isDefined should be(true)
    getNewDatabaseNames().size should be(1)
  }

  it("applies pending evolutions to existing customers and isolates a failing one") {
    val result = register("first", "acct_first")
    status(result) should be(200)
    val organization = await(organizationService.getByUserId(session(result).get("user").get)).get
    val services = await(customerRouter.getByOrganizationId(organization.id)).get
    val db = services.stripeAccountService.dbConfigProvider.get[slick.jdbc.JdbcProfile].db

    val downScript = await(db.run { sql"SELECT revert_script FROM play_evolutions WHERE id = 2".as[String].head })
    await(db.run { DBIO.seq(sqlu"#$downScript", sqlu"DELETE FROM play_evolutions WHERE id = 2") })
    val (missing, _) = makeOrganization(databaseName = Some("bor_test_missing"))

    migrator.migrateAll()

    await(db.run { sql"SELECT count(*) FROM play_evolutions WHERE state = 'applied'".as[Int].head }) should be(2)
    await(customerDatabaseService.getByOrganizationId(organization.id)).get.base.status should be(CustomerDatabase.Status.Ready)
    await(customerDatabaseService.getByOrganizationId(missing.id)).get.base.status should be(CustomerDatabase.Status.Failed)
  }

  it("shows the login page instead of redirecting to the setup when there is no user") {
    await(customerDatabaseService.getAllOrganizationIds()).foreach { id => await(organizationService.deleteWithMembers(id)) }
    status(route(app, FakeRequest(GET, "/login")).get) should be(200)
  }
}
