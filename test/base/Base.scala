package base

import ch.qos.logback.classic.Level
import customer.{CustomerRouter, CustomerServices}
import database.models.main.{Organization, User}
import database.models.*
import database.models.metronome.*
import database.models.stripe.*
import database.services.*
import framework.{Instant, PlayConfig}
import mockws.MockWSHelpers.Action
import org.jobrunr.storage.StorageProvider
import org.jobrunr.storage.StorageProviderUtils.DatabaseOptions
import org.openqa.selenium.StaleElementReferenceException
import org.scalatest.exceptions.TestFailedException
import org.scalatest.funspec.AnyFunSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.{BeforeAndAfter, BeforeAndAfterAll, BeforeAndAfterEach}
import org.slf4j.LoggerFactory
import play.api.db.evolutions.EvolutionsApi
import play.api.db.slick.DatabaseConfigProvider
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.libs.json.Json
import play.api.libs.ws.WSClient
import play.api.mvc.Results.Ok
import play.api.test.Helpers.POST
import play.api.{Application, Configuration, Mode, inject}
import process.*
import services.{ExchangeRate, MetronomeDataExportPostgresUserService}
import slick.basic.DatabaseConfig
import slick.jdbc.JdbcProfile

import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import scala.concurrent.Future

object Base {
  val PORT = 9002
  val IS_MAC: Boolean = sys.props("os.name").toLowerCase.contains("mac")

  lazy val appConfig: Map[String, Any] = Map(
    "slick.dbs.default.db.properties.url" -> "postgres://bor_dev_user:dev@localhost:5432/bor_test",
    "slick.dbs.main.db.properties.url" -> "postgres://bor_dev_user:dev@localhost:5432/bor_test",
    "play.evolutions.enabled" -> false,
    "app.baseUrl" -> s"http://localhost:$PORT"
  )
}

class Base extends AnyFunSpec with BeforeAndAfter with BeforeAndAfterAll with BeforeAndAfterEach with Matchers {
  import Base.*

  def extraConfig: Map[String, Any] = Map.empty

  lazy val app: Application = new GuiceApplicationBuilder()
    .configure(Configuration.from(appConfig ++ extraConfig))
    .in(Mode.Test)
    .overrides(inject.bind[WSClient].to[FakeOrRealWSClient])
    .build()

  lazy val dbConfigProvider: DatabaseConfigProvider = app.injector.instanceOf[DatabaseConfigProvider]
  lazy val dbConfig: DatabaseConfig[JdbcProfile] = dbConfigProvider.get[JdbcProfile]

  lazy val config: PlayConfig = app.injector.instanceOf[PlayConfig]
  lazy val stripeTestApikey: String = config.getOptString("stripe.testModeApiKeyForTest").getOrElse(sys.env("STRIPE_TEST_API_KEY"))
  lazy val ws: FakeOrRealWSClient = app.injector.instanceOf[FakeOrRealWSClient]

  lazy val customerRouter: CustomerRouter = app.injector.instanceOf[CustomerRouter]
  lazy val customerServices: CustomerServices = customerRouter.getDefault()

  lazy val organizationService: OrganizationService = app.injector.instanceOf[OrganizationService]
  lazy val customerDatabaseService: CustomerDatabaseService = app.injector.instanceOf[CustomerDatabaseService]
  lazy val stripeAccountOwnerService: StripeAccountOwnerService = app.injector.instanceOf[StripeAccountOwnerService]
  lazy val userService: UserService = app.injector.instanceOf[UserService]
  lazy val stripeAccountService: StripeAccountService = customerServices.get[StripeAccountService]

  lazy val rawStripeObjectService: RawStripeObjectService = customerServices.get[RawStripeObjectService]
  lazy val invoiceService: InvoiceService = customerServices.get[InvoiceService]
  lazy val invoiceLineItemService: InvoiceLineItemService = customerServices.get[InvoiceLineItemService]
  lazy val invoicePaymentService: InvoicePaymentService = customerServices.get[InvoicePaymentService]
  lazy val customerBalanceTransactionService: CustomerBalanceTransactionService = customerServices.get[CustomerBalanceTransactionService]
  lazy val paymentIntentService: PaymentIntentService = customerServices.get[PaymentIntentService]
  lazy val fileService: FileService = app.injector.instanceOf[FileService]

  lazy val transactionService: TransactionService = customerServices.get[TransactionService]
  lazy val metronomeDraftInvoiceService: MetronomeDraftInvoiceService = customerServices.get[MetronomeDraftInvoiceService]
  lazy val metronomeInvoiceService: MetronomeInvoiceService = customerServices.get[MetronomeInvoiceService]
  lazy val metronomeDataExportPostgresUserService: MetronomeDataExportPostgresUserService = customerServices.get[MetronomeDataExportPostgresUserService]

  var idRunner: Int = 0
  var stripeAccount: StripeAccount = scala.compiletime.uninitialized

  def genId(): Int = {
    idRunner += 1
    idRunner
  }

  def await[T](future: Future[T]): T = {
    import play.api.test.Helpers
    Helpers.await(future, 120, TimeUnit.SECONDS)
  }

  def resetDatabase(): Unit = {
    // Initialize play.api.db.evolutions.DefaultEvolutionsApi, so we can set the log level dynamically.
    app.injector.instanceOf[EvolutionsApi]

    // Silence the logs from evolutions
    LoggerFactory
      .getLogger("play.api.db.evolutions")
      .asInstanceOf[ch.qos.logback.classic.Logger]
      .setLevel(Level.INFO)

    {
      import framework.PostgresProfile.api.*
      val db = dbConfig.db

      val tables = await(db.run {
        sql"SELECT tablename FROM pg_tables WHERE schemaname='public' ORDER BY tablename ASC;"
          .as[String]
      })
      tables.foreach { table => await(db.run { sqlu"""DROP TABLE IF EXISTS "#$table" CASCADE;""" }) }

      val schemas = await(db.run {
        sql"SELECT DISTINCT schemaname FROM pg_tables WHERE schemaname NOT IN ('public', 'pg_catalog') ORDER BY schemaname ASC;"
          .as[String]
      })
      schemas.foreach { schema => await(db.run { sqlu"""DROP SCHEMA IF EXISTS "#$schema" CASCADE;""" }) }

      val _ = await(db.run {
        sqlu"DROP USER IF EXISTS #${metronomeDataExportPostgresUserService.getMetronomeUsername()};"
      })

      app.injector.instanceOf[EvolutionsApi].applyFor("main", metaTable = "play_evolutions_main")
      app.injector.instanceOf[EvolutionsApi].applyFor("default")


      LoggerFactory
        .getLogger("org.jobrunr")
        .asInstanceOf[ch.qos.logback.classic.Logger]
        .setLevel(Level.WARN)
      app.injector.instanceOf[StorageProvider].setUpStorageProvider(DatabaseOptions.CREATE)
    }
  }

  override def beforeEach(): Unit = {
    ws.clearMockedRoutes()
    ws.addMockedRoutes {
      // Mock Sendgrid's endpoint
      case (POST, s"https://api.sendgrid.com/v3/mail/send") =>
        Action { req => Ok(Json.obj()) }
    }
    resetDatabase()
    super.beforeEach()
    Instant.mockTimeForTest(java.time.Instant.parse("2025-09-22T07:00:00Z"))
    stripeAccount = makeStripeAccount()
  }

  override def afterAll(): Unit = {
    await(app.stop())
  }

  private val WAIT_UNTIL_TIMEOUT_MILLIS = 15000
  def waitUntil(fn: => Boolean): Unit = {
    val newFn = () => {
      try {
        fn
      } catch {
        case _: StaleElementReferenceException   => false
        case _: NoSuchElementException           => false
        case _: java.util.NoSuchElementException => false
      }
    }

    val startTime = System.currentTimeMillis()
    while ((System.currentTimeMillis() - startTime) < WAIT_UNTIL_TIMEOUT_MILLIS) {
      Thread.sleep(250)

      if (newFn()) return
    }

    throw new TestFailedException("waitUntil failed.", 1)
  }

  def makeUser(
    email: String = s"test${genId()}@random.email",
    password: String = "pass"
  ): User = {
    await(customerDatabaseService.getAllOrganizationIds()).headOption match {
      case Some(organizationId) =>
        val user = await(userService.create(UserService.CreateData(username = email, password = password)))
        await(organizationService.addMember(organizationId, user.id))
        user
      case None => makeOrganization(username = email, password = password)._2
    }
  }

  def makeOrganization(
    name: String = s"Organization ${genId()}",
    username: String = s"test${genId()}@random.email",
    password: String = "pass",
    databaseName: Option[String] = None
  ): (Organization, User) = {
    await(
      organizationService.createWithOwner(
        OrganizationService.CreateData(
          name = name,
          username = username,
          password = password,
          databaseServerId = None,
          databaseName = databaseName,
          stripeAccountId = None
        )
      )
    )
  }

  def makeStripeAccount(
    id: String = "",
    name: String = s"Test account ${genId()}",
    defaultCurrency: String = "usd",
    isLivemode: Boolean = true,
    apiKey: String = s"sk_test_${genId()}"
  ): StripeAccount = {
    await(
      stripeAccountService.upsert(
        id = id,
        name = name,
        defaultCurrency = defaultCurrency,
        isLivemode = isLivemode,
        apiKey = apiKey
      )
    )
  }


  def makeInvoice(
    id: String = s"in_${genId()}",
    customerId: String = "cus_1",
    number: Option[String] = None,
    total: Long = 10000,
    amountPaid: Long = 0,
    amountOverpaid: Long = 0,
    amountRemaining: Long = 0,
    currency: String = "usd",
    finalizedAt: Option[Instant] = None,
    paidAt: Option[Instant] = None,
    dueAt: Option[Instant] = None,
    markedUncollectibleAt: Option[Instant] = None,
    voidedAt: Option[Instant] = None,
    startingBalance: Option[Long] = None,
    endingBalance: Option[Long] = None,
    status: String = "open",
    syncedAt: Instant = Instant.now()
  ): StripeInvoice = await(invoiceService.createForTest(StripeInvoice(
    stripeAccountId = stripeAccount.id,
    liveMode = true,
    id = id,
    customerId = customerId,
    number = number,
    total = total,
    amountPaid = amountPaid,
    amountOverpaid = amountOverpaid,
    amountRemaining = amountRemaining,
    currency = currency,
    finalizedAt = finalizedAt,
    paidAt = paidAt,
    dueAt = dueAt,
    markedUncollectibleAt = markedUncollectibleAt,
    voidedAt = voidedAt,
    startingBalance = startingBalance,
    endingBalance = endingBalance,
    status = status,
    syncedAt = syncedAt
  )))

  def makeInvoiceLineItem(
    id: String = s"li_${genId()}",
    invoiceId: String = "in_1",
    description: Option[String] = None,
    amount: Long = 1000,
    currency: String = "usd",
    startedAt: Option[Instant] = None,
    endedAt: Option[Instant] = None,
    rank: Int = 0,
    invoiceItemId: Option[String] = None,
    subscriptionItemId: Option[String] = None,
    priceId: Option[String] = None,
    pricingUnitAmountDecimal: Option[String] = None,
    customerId: String = "cus_1",
    syncedAt: Instant = Instant.now()
  ): StripeInvoiceLineItem = await(invoiceLineItemService.createForTest(StripeInvoiceLineItem(
    stripeAccountId = "",
    liveMode = true,
    id = id,
    invoiceId = invoiceId,
    description = description,
    amount = amount,
    currency = currency,
    startedAt = startedAt,
    endedAt = endedAt,
    rank = rank,
    invoiceItemId = invoiceItemId,
    subscriptionItemId = subscriptionItemId,
    priceId = priceId,
    pricingUnitAmountDecimal = pricingUnitAmountDecimal,
    customerId = customerId,
    syncedAt = syncedAt
  )))

  def makeRichInvoiceLineItem(
    base: StripeInvoiceLineItem = makeInvoiceLineItem(),
    invoiceItem: Option[RichStripeInvoiceItem] = None,
    subscriptionItem: Option[StripeSubscriptionItem] = None,
    price: Option[RichStripePrice] = None,
    meterEventSummaries: Seq[StripeMeterEventSummary] = Seq.empty,
    startedAtExchangeRate: ExchangeRate = ExchangeRate.sameCurrency("usd"),
    pretaxCreditAmounts: Seq[RichStripeInvoiceLineItemPretaxCreditAmount] = Seq.empty,
    taxes: Seq[StripeInvoiceLineItemTax] = Seq.empty,
    creditBalanceTransactionsAppliedOnVoid: Seq[RichStripeCreditBalanceTransaction] = Seq.empty
  ): RichStripeInvoiceLineItem = RichStripeInvoiceLineItem(
    base = base,
    invoiceItem = invoiceItem,
    subscriptionItem = subscriptionItem,
    price = price,
    meterEventSummaries = meterEventSummaries,
    startedAtExchangeRate = startedAtExchangeRate,
    pretaxCreditAmounts = pretaxCreditAmounts,
    taxes = taxes,
    creditBalanceTransactionsAppliedOnVoid = creditBalanceTransactionsAppliedOnVoid
  )

  def makeInvoiceLineItemDiscountAmount(
    rank: Int = 0,
    invoiceLineItemId: String = s"li_${genId()}",
    amount: Long = 100,
    discountId: String = "discount_test"
  ): StripeInvoiceLineItemDiscountAmount = StripeInvoiceLineItemDiscountAmount(
    stripeAccountId = "",
    liveMode = false,
    rank = rank,
    invoiceLineItemId = invoiceLineItemId,
    amount = amount,
    discountId = discountId
  )

  def makeInvoiceLineItemTax(
    rank: Int = 0,
    invoiceLineItemId: String = s"li_${genId()}",
    amount: Long = 100,
    taxBehaviour: String = "exclusive",
    taxRateId: Option[String] = Some("txr_test")
  ): StripeInvoiceLineItemTax = StripeInvoiceLineItemTax(
    stripeAccountId = "",
    liveMode = false,
    rank = rank,
    invoiceLineItemId = invoiceLineItemId,
    amount = amount,
    taxBehaviour = taxBehaviour,
    taxRateId = taxRateId
  )

  def makeCreditNoteLineItemTax(
    rank: Int = 0,
    creditNoteLineItemId: String = s"cnli_${genId()}",
    amount: Long = 100,
    taxBehavior: String = "exclusive"
  ): StripeCreditNoteLineItemTax = StripeCreditNoteLineItemTax(
    stripeAccountId = "",
    liveMode = false,
    rank = rank,
    creditNoteLineItemId = creditNoteLineItemId,
    amount = amount,
    taxBehavior = taxBehavior
  )

  def makeCreditGrant(
    id: String = s"credgr_${genId()}",
    customer: String = "cus_1",
    amount: Option[Long] = None,
    currency: Option[String] = None,
    category: String = "paid",
    createdAt: Instant = Instant.now(),
    effectiveAt: Instant = Instant.now(),
    expiresAt: Option[Instant] = None,
    voidedAt: Option[Instant] = None
  ): StripeCreditGrant = StripeCreditGrant(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    customer = customer,
    amount = amount,
    currency = currency,
    category = category,
    createdAt = createdAt,
    effectiveAt = effectiveAt,
    expiresAt = expiresAt,
    voidedAt = voidedAt
  )

  def makeCreditBalanceTransaction(
    id: String = s"cbtxn_${genId()}",
    createdAt: Instant = Instant.now(),
    effectiveAt: Instant = Instant.now(),
    `type`: String = "credit",
    creditGrantId: String = "credgr_1",
    creditAmount: Option[Long] = None,
    creditCurrency: Option[String] = None,
    creditType: Option[String] = None,
    creditInvoiceVoidedInvoiceId: Option[String] = None,
    creditInvoiceVoidedInvoiceLineItemId: Option[String] = None,
    debitAmount: Option[Long] = None,
    debitCurrency: Option[String] = None,
    debitType: Option[String] = None,
    debitCreditsAppliedInvoiceId: Option[String] = None,
    debitCreditsAppliedInvoiceLineItemId: Option[String] = None,
    syncedAt: Instant = Instant.now(),
  ): StripeCreditBalanceTransaction = StripeCreditBalanceTransaction(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    createdAt = createdAt,
    effectiveAt = effectiveAt,
    `type` = Some(`type`),
    creditGrantId = creditGrantId,
    creditAmount = creditAmount,
    creditCurrency = creditCurrency,
    creditType = creditType,
    creditInvoiceVoidedInvoiceId = creditInvoiceVoidedInvoiceId,
    creditInvoiceVoidedInvoiceLineItemId = creditInvoiceVoidedInvoiceLineItemId,
    debitAmount = debitAmount,
    debitCurrency = debitCurrency,
    debitType = debitType,
    debitCreditsAppliedInvoiceId = debitCreditsAppliedInvoiceId,
    debitCreditsAppliedInvoiceLineItemId = debitCreditsAppliedInvoiceLineItemId,
    syncedAt = syncedAt
  )

  def makeRichCreditBalanceTransaction(
    base: StripeCreditBalanceTransaction = makeCreditBalanceTransaction(),
    creditGrant: Option[StripeCreditGrant] = None
  ): RichStripeCreditBalanceTransaction = RichStripeCreditBalanceTransaction(
    base = base,
    creditGrant = creditGrant
  )

  // A credit balance transaction that grants credits into a grant (credit side).
  def makeGrantedCreditBalanceTransaction(
    id: String = s"cbtxn_${genId()}",
    amount: Long = 100,
    currency: String = "usd",
    category: String = "paid",
    effectiveAt: Instant = Instant.now(),
    syncedAt: Instant = Instant.now(),
  ): RichStripeCreditBalanceTransaction = makeRichCreditBalanceTransaction(
    base = makeCreditBalanceTransaction(
      id = id,
      `type` = "credit",
      effectiveAt = effectiveAt,
      creditAmount = Some(amount),
      creditCurrency = Some(currency),
      creditType = Some("credits_granted"),
      syncedAt = syncedAt,
    ),
    creditGrant = Some(makeCreditGrant(amount = Some(amount), currency = Some(currency), category = category)),
  )

  // A credit balance transaction that expires unused credits (debit side).
  def makeExpiredCreditBalanceTransaction(
    id: String = s"cbtxn_${genId()}",
    amount: Long = 100,
    currency: String = "usd",
    category: String = "paid",
    effectiveAt: Instant = Instant.now(),
    syncedAt: Instant = Instant.now(),
  ): RichStripeCreditBalanceTransaction = makeRichCreditBalanceTransaction(
    base = makeCreditBalanceTransaction(
      id = id,
      `type` = "debit",
      effectiveAt = effectiveAt,
      debitAmount = Some(amount),
      debitCurrency = Some(currency),
      debitType = Some("credits_expired"),
      syncedAt = syncedAt,
    ),
    creditGrant = Some(makeCreditGrant(amount = Some(amount), currency = Some(currency), category = category)),
  )

  // A credit balance transaction that voids a grant's remaining credits (debit side).
  def makeVoidedCreditBalanceTransaction(
    id: String = s"cbtxn_${genId()}",
    amount: Long = 100,
    currency: String = "usd",
    category: String = "paid",
    effectiveAt: Instant = Instant.now(),
    syncedAt: Instant = Instant.now(),
  ): RichStripeCreditBalanceTransaction = makeRichCreditBalanceTransaction(
    base = makeCreditBalanceTransaction(
      id = id,
      `type` = "debit",
      effectiveAt = effectiveAt,
      debitAmount = Some(amount),
      debitCurrency = Some(currency),
      debitType = Some("credits_voided"),
      syncedAt = syncedAt,
    ),
    creditGrant = Some(makeCreditGrant(amount = Some(amount), currency = Some(currency), category = category)),
  )

  def makeInvoiceLineItemPretaxCreditAmount(
    rank: Int = 0,
    invoiceLineItemId: String = s"li_${genId()}",
    amount: Long = 100,
    discountId: Option[String] = None,
    creditBalanceTransactionId: Option[String] = Some("cbtxn_test"),
    `type`: String = "credit_balance_transaction"
  ): StripeInvoiceLineItemPretaxCreditAmount = StripeInvoiceLineItemPretaxCreditAmount(
    stripeAccountId = "",
    liveMode = false,
    rank = rank,
    invoiceLineItemId = invoiceLineItemId,
    amount = amount,
    discountId = discountId,
    creditBalanceTransactionId = creditBalanceTransactionId,
    `type` = `type`
  )

  def makeRichInvoiceLineItemPretaxCreditAmount(
    base: StripeInvoiceLineItemPretaxCreditAmount = makeInvoiceLineItemPretaxCreditAmount(),
    discount: Option[StripeDiscount] = None,
    creditBalanceTransaction: Option[RichStripeCreditBalanceTransaction] = None
  ): RichStripeInvoiceLineItemPretaxCreditAmount = RichStripeInvoiceLineItemPretaxCreditAmount(
    base = base,
    discount = discount,
    creditBalanceTransaction = creditBalanceTransaction
  )

  def makeDiscountPretaxCreditAmount(
    rank: Int = 0,
    amount: Long = 100,
    discountId: String = "di_test"
  ): RichStripeInvoiceLineItemPretaxCreditAmount = makeRichInvoiceLineItemPretaxCreditAmount(
    base = makeInvoiceLineItemPretaxCreditAmount(
      rank = rank,
      amount = amount,
      discountId = Some(discountId),
      creditBalanceTransactionId = None,
      `type` = "discount"
    )
  )

  def makeCoupon(
    id: String = s"coupon_${genId()}",
    amountOff: Option[Long] = None,
    currency: Option[String] = None,
    percentOff: Option[Double] = None
  ): StripeCoupon = StripeCoupon(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    amountOff = amountOff,
    currency = currency,
    percentOff = percentOff
  )

  def makeRichDiscount(
    id: String = s"di_${genId()}",
    coupon: Option[StripeCoupon] = None
  ): RichStripeDiscount = RichStripeDiscount(
    base = StripeDiscount(stripeAccountId = "", liveMode = false, id = id, couponId = coupon.map(_.id)),
    coupon = coupon
  )

  def makeTaxRate(
    id: String = s"txr_${genId()}",
    inclusive: Boolean = false,
    percentage: Double = 0.0,
    flatAmount: Option[Long] = None,
    flatAmountCurrency: Option[String] = None,
    rateType: Option[String] = None
  ): StripeTaxRate = StripeTaxRate(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    inclusive = inclusive,
    percentage = percentage,
    flatAmount = flatAmount,
    flatAmountCurrency = flatAmountCurrency,
    rateType = rateType
  )

  def makeRichInvoiceItem(
    base: StripeInvoiceItem = makeInvoiceItem(),
    discounts: Seq[RichStripeDiscount] = Seq.empty,
    taxRates: Seq[StripeTaxRate] = Seq.empty,
    createdAtExchangeRate: Option[ExchangeRate] = Some(ExchangeRate.sameCurrency("usd"))
  ): RichStripeInvoiceItem = RichStripeInvoiceItem(
    base = base,
    discounts = discounts,
    taxRates = taxRates,
    createdAtExchangeRate = createdAtExchangeRate
  )

  def makeInvoiceItem(
    id: String = s"ii_${genId()}",
    invoiceId: Option[String] = Some("in_1"),
    customerId: String = "cus_1",
    amount: Long = 1000,
    currency: String = "usd",
    description: Option[String] = None,
    startedAt: Option[Instant] = None,
    endedAt: Option[Instant] = None,
    discountIds: List[String] = List.empty,
    taxRateIds: List[String] = List.empty,
    priceId: Option[String] = None,
    productId: Option[String] = None,
    createdAt: Instant = Instant.now(),
    syncedAt: Instant = Instant.now()
  ): StripeInvoiceItem = StripeInvoiceItem(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    invoiceId = invoiceId,
    customerId = customerId,
    amount = amount,
    currency = currency,
    description = description,
    startedAt = startedAt,
    endedAt = endedAt,
    discountIds = discountIds,
    taxRateIds = taxRateIds,
    priceId = priceId,
    productId = productId,
    createdAt = createdAt,
    syncedAt = syncedAt
  )

  def makeRichInvoice(
    base: StripeInvoice = makeInvoice(),
    lineItems: Seq[RichStripeInvoiceLineItem] = Seq.empty,
    payments: Seq[RichStripeInvoicePayment] = Seq.empty,
    customerBalanceTransactions: Seq[StripeCustomerBalanceTransaction] = Seq.empty,
    creditNotes: Seq[RichStripeCreditNote] = Seq.empty,
    finalizedAtExchangeRate: Option[ExchangeRate] = Some(ExchangeRate.sameCurrency("usd")),
  ): RichStripeInvoice = {
    RichStripeInvoice(
      base = base,
      lineItems = lineItems,
      payments = payments,
      customerBalanceTransactions = customerBalanceTransactions,
      creditNotes = creditNotes,
      finalizedAtExchangeRate = finalizedAtExchangeRate,
    )
  }

  def makeCustomerBalanceTransaction(
    id: String = s"cbt_${genId()}",
    amount: Long = 1000,
    created: Instant = Instant.now(),
    currency: String = "usd",
    customerId: String = "cus_1",
    description: Option[String] = None,
    endingBalance: Long = 1000,
    invoiceId: Option[String] = None,
    creditNoteId: Option[String] = None,
    `type`: String = "invoice_too_large",
    syncedAt: Instant = Instant.now()
  ): StripeCustomerBalanceTransaction = StripeCustomerBalanceTransaction(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    amount = amount,
    createdAt = created,
    currency = currency,
    customerId = customerId,
    description = description,
    endingBalance = endingBalance,
    invoiceId = invoiceId,
    creditNoteId = creditNoteId,
    `type` = `type`,
    syncedAt = syncedAt
  )

  def makeCreditNote(
    id: String = s"cn_${genId()}",
    `type`: String = "pre_payment",
    invoiceId: String = "in_1",
    currency: String = "usd",
    total: Long = 1000,
    prePaymentAmount: Long = 0,
    customerBalanceTransactionId: Option[String] = None,
    outOfBandAmount: Option[Long] = None,
    createdAt: Instant = Instant.now(),
    effectiveAt: Option[Instant] = None,
    voidedAt: Option[Instant] = None,
  ): StripeCreditNote = StripeCreditNote(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    `type` = `type`,
    invoiceId = invoiceId,
    currency = currency,
    total = total,
    prePaymentAmount = prePaymentAmount,
    customerBalanceTransactionId = customerBalanceTransactionId,
    outOfBandAmount = outOfBandAmount,
    createdAt = createdAt,
    effectiveAt = effectiveAt,
    voidedAt = voidedAt
  )

  def makeRichCreditNote(
    base: StripeCreditNote = makeCreditNote(),
    customerBalanceTransaction: Option[StripeCustomerBalanceTransaction] = None,
    lines: Seq[RichStripeCreditNoteLineItem] = Seq.empty,
    refunds: Seq[RichStripeCreditNoteRefund] = Seq.empty,
  ): RichStripeCreditNote = RichStripeCreditNote(
    base = base,
    customerBalanceTransaction = customerBalanceTransaction,
    lines = lines,
    refunds = refunds
  )

  def makeCreditNoteLineItem(
    id: String = s"cnli_${genId()}",
    creditNoteId: String = "cn_1",
    rank: Int = 0,
    amount: Long = 1000,
    `type`: String = "credit_note_line_item",
    invoiceLineItemId: Option[String] = None,
  ): StripeCreditNoteLineItem = StripeCreditNoteLineItem(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    description = None,
    creditNoteId = creditNoteId,
    rank = rank,
    amount = amount,
    `type` = `type`,
    invoiceLineItemId = invoiceLineItemId
  )

  def makeRichCreditNoteLineItem(
    base: StripeCreditNoteLineItem = makeCreditNoteLineItem(),
    pretaxCreditAmounts: Seq[RichStripeCreditNoteLineItemPretaxCreditAmount] = Seq.empty,
    taxes: Seq[StripeCreditNoteLineItemTax] = Seq.empty,
  ): RichStripeCreditNoteLineItem = RichStripeCreditNoteLineItem(
    base = base,
    pretaxCreditAmounts = pretaxCreditAmounts,
    taxes = taxes
  )

  def makeCreditNoteLineItemPretaxCreditAmount(
    rank: Int = 0,
    creditNoteLineItemId: String = s"cnli_${genId()}",
    amount: Long = 100,
    discountId: Option[String] = None,
    creditBalanceTransactionId: Option[String] = Some("cbtxn_test"),
    `type`: String = "credit_balance_transaction"
  ): StripeCreditNoteLineItemPretaxCreditAmount = StripeCreditNoteLineItemPretaxCreditAmount(
    rank = rank,
    creditNoteLineItemId = creditNoteLineItemId,
    amount = amount,
    discountId = discountId,
    creditBalanceTransactionId = creditBalanceTransactionId,
    `type` = `type`
  )

  def makeRichCreditNoteLineItemPretaxCreditAmount(
    base: StripeCreditNoteLineItemPretaxCreditAmount = makeCreditNoteLineItemPretaxCreditAmount(),
    discount: Option[StripeDiscount] = None,
    creditBalanceTransaction: Option[RichStripeCreditBalanceTransaction] = None
  ): RichStripeCreditNoteLineItemPretaxCreditAmount = RichStripeCreditNoteLineItemPretaxCreditAmount(
    base = base,
    discount = discount,
    creditBalanceTransaction = creditBalanceTransaction
  )

  def makeCreditNoteDiscountPretaxCreditAmount(
    rank: Int = 0,
    amount: Long = 100,
    discountId: String = "di_test"
  ): RichStripeCreditNoteLineItemPretaxCreditAmount = makeRichCreditNoteLineItemPretaxCreditAmount(
    base = makeCreditNoteLineItemPretaxCreditAmount(
      rank = rank,
      amount = amount,
      discountId = Some(discountId),
      creditBalanceTransactionId = None,
      `type` = "discount"
    )
  )

  def makeCreditNoteRefund(
    creditNoteId: String = "cn_1",
    rank: Int = 0,
    refundId: Option[String] = None,
    `type`: String = "refund",
    amountRefunded: Long = 1000,
    paymentRecordRefundId: Option[String] = None,
  ): StripeCreditNoteRefund = StripeCreditNoteRefund(
    stripeAccountId = "",
    liveMode = false,
    creditNoteId = creditNoteId,
    rank = rank,
    refundId = refundId,
    `type` = `type`,
    amountRefunded = amountRefunded,
    paymentRecordRefundId = paymentRecordRefundId
  )

  def makeRichCreditNoteRefund(
    base: StripeCreditNoteRefund = makeCreditNoteRefund(),
    refund: Option[RichStripeRefund] = None
  ): RichStripeCreditNoteRefund = RichStripeCreditNoteRefund(
    base = base.copy(refundId = refund.map(_.base.id)),
    refund = refund
  )

  def makeInvoicePayment(
    id: String = s"ip_${genId()}",
    amountPaid: Option[Long] = None,
    amountRequested: Option[Long] = Some(1000),
    currency: String = "usd",
    invoiceId: String = "in_1",
    chargeId: Option[String] = None,
    paymentIntentId: Option[String] = None,
    paymentRecordId: Option[String] = None,
    paymentType: Option[String] = Some("card"),
    createdAt: Instant = Instant.now(),
    canceledAt: Option[Instant] = None,
    paidAt: Option[Instant] = None,
    status: String = "succeeded",
    syncedAt: Instant = Instant.now()
  ): StripeInvoicePayment = StripeInvoicePayment(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    amountPaid = amountPaid,
    amountRequested = amountRequested,
    currency = currency,
    invoiceId = invoiceId,
    chargeId = chargeId,
    paymentIntentId = paymentIntentId,
    paymentRecordId = paymentRecordId,
    paymentType = paymentType,
    createdAt = createdAt,
    canceledAt = canceledAt,
    paidAt = paidAt,
    status = status,
    syncedAt = syncedAt
  )

  def makeRichInvoicePayment(
    base: StripeInvoicePayment = makeInvoicePayment(),
    charge: Option[RichStripeCharge] = None,
    paymentIntent: Option[RichStripePaymentIntent] = None,
  ): RichStripeInvoicePayment = RichStripeInvoicePayment(
    base = base.copy(
      amountPaid = base.amountPaid
        .orElse(charge.map(_.base.amount))
        .orElse(paymentIntent.flatMap(_.charge.map(_.base.amount))),
      paidAt = base.paidAt
        .orElse(charge.map(_.base.created))
        .orElse(paymentIntent.flatMap(_.charge.map(_.base.created)))
    ),
    charge = charge,
    paymentIntent = paymentIntent,
  )

  def makePaymentIntent(
    id: String = s"pi_${genId()}",
    customerId: Option[String] = Some("cus_1"),
    description: Option[String] = None,
    latestChargeId: Option[String] = None,
    syncedAt: Instant = Instant.now()
  ): StripePaymentIntent = StripePaymentIntent(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    customerId = customerId,
    amount = 10L,
    currency = "usd",
    description = description,
    latestChargeId = latestChargeId,
    syncedAt = syncedAt
  )

  def makeRichPaymentIntent(
    base: StripePaymentIntent = makePaymentIntent(),
    charge: Option[RichStripeCharge] = None
  ): RichStripePaymentIntent = RichStripePaymentIntent(
    base = base,
    charge = charge
  )

  def makeTransaction(
    id: String = s"in_${genId()}",
    tpe: Transaction.Type = Transaction.Type.Invoice,
    status: Transaction.Status = Transaction.Status.Undetermined,
    customerId: Option[String] = Some("cus_1"),
    title: Option[String] = None,
    settlementTotalValue: Option[Long] = None,
    settlementCurrency: Option[String] = None,
    startedAt: Option[Instant] = Some(Instant.now()),
    processedAt: Option[Instant] = None,
    syncedAt: Option[Instant] = Some(Instant.now()),
    batchTimestamp: Instant = Instant.now()
  ): Transaction = Transaction(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    tpe = tpe,
    status = status,
    customerId = customerId,
    title = title,
    settlementTotalValue = settlementTotalValue,
    settlementCurrency = settlementCurrency,
    startedAt = startedAt,
    processedAt = processedAt,
    syncedAt = syncedAt,
    batchTimestamp = batchTimestamp
  )

  def makeProcessInvoice(
    transaction: Transaction,
    invoice: RichStripeInvoice,
    metronomeInvoice: Option[RichMetronomeInvoice] = None,
  ): ProcessInvoice = ProcessInvoice(
    transaction = transaction,
    invoice = invoice,
    metronomeInvoice = metronomeInvoice
  )

  def makeProcessStandaloneCharge(
    transaction: Transaction,
    charge: RichStripeCharge
  ): ProcessStandaloneCharge = ProcessStandaloneCharge(
    transaction = transaction,
    charge = charge
  )

  def makeProcessUnbilledInvoiceItem(
    transaction: Transaction,
    invoiceItem: RichStripeInvoiceItem
  ): ProcessUnbilledInvoiceItem = ProcessUnbilledInvoiceItem(
    transaction = transaction,
    invoiceItem = invoiceItem
  )

  def makeProcessStandalonePaymentIntent(
    transaction: Transaction,
    paymentIntent: RichStripePaymentIntent
  ): ProcessStandalonePaymentIntent = ProcessStandalonePaymentIntent(
    transaction = transaction,
    paymentIntent = paymentIntent
  )

  def makeProcessUnbilledUsageSubscriptionItem(
    transaction: Transaction,
    subscriptionItem: RichStripeSubscriptionItem
  ): ProcessUnbilledUsageSubscriptionItem = ProcessUnbilledUsageSubscriptionItem(
    transaction = transaction,
    subscriptionItem = subscriptionItem
  )

  def makeProcessCreditBalanceTransaction(
    transaction: Transaction,
    creditBalanceTransaction: RichStripeCreditBalanceTransaction
  ): ProcessCreditBalanceTransaction = ProcessCreditBalanceTransaction(
    transaction = transaction,
    creditBalanceTransaction = creditBalanceTransaction
  )

  def makeProcessCustomerBalanceTransaction(
    transaction: Transaction,
    customerBalanceTransaction: StripeCustomerBalanceTransaction
  ): ProcessCustomerBalanceTransaction = ProcessCustomerBalanceTransaction(
    transaction = transaction,
    customerBalanceTransaction = customerBalanceTransaction
  )

  def makeSubscription(
    id: String = s"sub_${genId()}",
    customerId: String = "cus_1",
    currency: String = "usd",
    status: String = "active",
    startDate: Instant = Instant.now(),
    discountIds: List[String] = List.empty,
    defaultTaxRateIds: List[String] = List.empty,
    syncedAt: Instant = Instant.now()
  ): StripeSubscription = StripeSubscription(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    customerId = customerId,
    currency = currency,
    status = status,
    startDate = startDate,
    discountIds = discountIds,
    defaultTaxRateIds = defaultTaxRateIds,
    syncedAt = syncedAt
  )

  def makeRichSubscription(
    base: StripeSubscription = makeSubscription(),
    discounts: Seq[RichStripeDiscount] = Seq.empty,
    defaultTaxRates: Seq[StripeTaxRate] = Seq.empty
  ): RichStripeSubscription = RichStripeSubscription(
    base = base,
    discounts = discounts,
    defaultTaxRates = defaultTaxRates
  )

  def makeSubscriptionItem(
    id: String = s"si_${genId()}",
    subscriptionId: String = "sub_1",
    priceId: String = "price_1",
    quantity: Long = 1,
    currentPeriodStart: Instant = Instant.now(),
    currentPeriodEnd: Instant = Instant.now().plus(30, ChronoUnit.DAYS),
    discountIds: List[String] = List.empty,
    taxRateIds: List[String] = List.empty,
    syncedAt: Instant = Instant.now()
  ): StripeSubscriptionItem = StripeSubscriptionItem(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    subscriptionId = subscriptionId,
    priceId = priceId,
    quantity = quantity,
    currentPeriodEnd = currentPeriodEnd,
    currentPeriodStart = currentPeriodStart,
    discountIds = discountIds,
    taxRateIds = taxRateIds,
    syncedAt = syncedAt
  )

  def makePrice(
    id: String = s"price_${genId()}",
    currency: String = "usd",
    productId: String = "prod_1",
    `type`: String = "recurring",
    billingScheme: String = "per_unit",
    unitAmount: Long = 5,
    tiersMode: Option[String] = None,
    recurringInterval: Option[String] = Some("month"),
    recurringIntervalCount: Option[Int] = Some(1),
    recurringMeterId: Option[String] = Some("meter_1"),
    recurringUsageType: Option[String] = Some("metered"),
    syncedAt: Instant = Instant.now()
  ): StripePrice = StripePrice(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    currency = currency,
    productId = productId,
    `type` = `type`,
    billingScheme = billingScheme,
    unitAmount = unitAmount,
    tiersMode = tiersMode,
    recurringInterval = recurringInterval,
    recurringIntervalCount = recurringIntervalCount,
    recurringMeterId = recurringMeterId,
    recurringUsageType = recurringUsageType,
    syncedAt = syncedAt
  )

  def makePriceTier(
    priceId: String = "price_1",
    flatAmount: Option[Long] = None,
    unitAmount: Option[Long] = None,
    upTo: Option[Long] = None,
    syncedAt: Instant = Instant.now()
  ): StripePriceTier = StripePriceTier(
    stripeAccountId = "",
    liveMode = false,
    priceId = priceId,
    flatAmount = flatAmount,
    unitAmount = unitAmount,
    upTo = upTo,
    syncedAt = syncedAt
  )

  def makeRichPrice(
    base: StripePrice = makePrice(),
    product: Option[StripeProduct] = None,
    tiers: Seq[StripePriceTier] = Seq.empty
  ): RichStripePrice = RichStripePrice(
    base = base,
    product = product,
    tiers = tiers
  )

  def makeMeterEventSummary(
    id: String = s"mes_${genId()}",
    aggregatedValue: Long = 100,
    meterId: String = "meter_1",
    customerId: String = "cus_1",
    startTime: Instant = Instant.now(),
    endTime: Instant = Instant.now().plus(30, ChronoUnit.DAYS),
    syncedAt: Instant = Instant.now()
  ): StripeMeterEventSummary = StripeMeterEventSummary(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    aggregatedValue = aggregatedValue,
    meterId = meterId,
    customerId = customerId,
    startTime = startTime,
    endTime = endTime,
    syncedAt = syncedAt
  )

  def makeRichSubscriptionItem(
    base: StripeSubscriptionItem = makeSubscriptionItem(),
    subscription: RichStripeSubscription = makeRichSubscription(),
    price: Option[RichStripePrice] = Some(makeRichPrice()),
    meterEventSummaries: Seq[StripeMeterEventSummary] = Seq.empty,
    discounts: Seq[RichStripeDiscount] = Seq.empty,
    taxRates: Seq[StripeTaxRate] = Seq.empty,
    currentPeriodStartExchangeRate: ExchangeRate = ExchangeRate.sameCurrency("usd")
  ): RichStripeSubscriptionItem = RichStripeSubscriptionItem(
    base = base,
    subscription = subscription,
    price = price,
    meterEventSummaries = meterEventSummaries,
    discounts = discounts,
    taxRates = taxRates,
    currentPeriodStartExchangeRate = currentPeriodStartExchangeRate
  )

  def makeRefund(
    id: String = s"re_${genId()}",
    balanceTransactionId: Option[String] = None,
    failureBalanceTransactionId: Option[String] = None,
    amount: Long = 1000,
    currency: String = "usd",
    chargeId: Option[String] = None,
    paymentIntentId: Option[String] = None,
    status: String = "succeeded",
    createdAt: Instant = Instant.now(),
    syncedAt: Instant = Instant.now()
  ): StripeRefund = StripeRefund(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    balanceTransactionId = balanceTransactionId,
    failureBalanceTransactionId = failureBalanceTransactionId,
    amount = amount,
    currency = currency,
    chargeId = chargeId,
    paymentIntentId = paymentIntentId,
    status = status,
    createdAt = createdAt,
    syncedAt = syncedAt
  )

  def makeRichRefund(
    base: StripeRefund = makeRefund(),
    balanceTransaction: Option[StripeBalanceTransaction] = None,
    failureBalanceTransaction: Option[StripeBalanceTransaction] = None,
    belongsToCreditNote: Boolean = false,
  ): RichStripeRefund = RichStripeRefund(
    base = base,
    balanceTransaction = balanceTransaction,
    failureBalanceTransaction = failureBalanceTransaction,
    belongsToCreditNote = belongsToCreditNote
  )

  def makeRichRefund2(
    amount: Long = 1000,
    currency: String = "usd",
    balanceTransactionAmount: Long = -1000,
    balanceTransactionCurrency: String = "usd",
    createdAt: Instant = Instant.now(),
    failureBalanceTransactionAmount: Option[Long] = None,
    failureBalanceTransactionCreatedAt: Option[Instant] = None,
    belongsToCreditNote: Boolean = false,
  ): RichStripeRefund = {
    RichStripeRefund(
      base = makeRefund(amount = amount, currency = currency),
      balanceTransaction = Some(makeBalanceTransaction(amount = balanceTransactionAmount, currency = balanceTransactionCurrency, createdAt = createdAt)),
      failureBalanceTransaction = failureBalanceTransactionAmount.map(amount => makeBalanceTransaction(amount = amount, currency = balanceTransactionCurrency, createdAt = failureBalanceTransactionCreatedAt.getOrElse(createdAt))),
      belongsToCreditNote = belongsToCreditNote
    )
  }

  def makeDispute(
    id: String = s"dp_${genId()}",
    balanceTransactionIds: Seq[String] = Seq.empty,
    amount: Long = 1000,
    currency: String = "usd",
    chargeId: Option[String] = None,
    paymentIntentId: Option[String] = None,
    status: String = "won",
    createdAt: Instant = Instant.now(),
    syncedAt: Instant = Instant.now()
  ): StripeDispute = StripeDispute(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    balanceTransactionIds = balanceTransactionIds.toList,
    amount = amount,
    currency = currency,
    chargeId = chargeId,
    paymentIntentId = paymentIntentId,
    status = status,
    createdAt = createdAt,
    syncedAt = syncedAt
  )

  def makeRichDispute2(
    amount: Long = 1000,
    currency: String = "usd",
    balanceTransactionAmount: Long = -1000,
    balanceTransactionFee: Long = 0,
    balanceTransactionCurrency: String = "usd",
    createdAt: Instant = Instant.now(),
    wonBalanceTransactionAmount: Option[Long] = None,
    wonBalanceTransactionCreatedAt: Option[Instant] = None,
  ): RichStripeDispute = {
    RichStripeDispute(
      base = makeDispute(amount = amount, currency = currency),
      balanceTransactions = Seq(
        Some(makeBalanceTransaction(
          amount = balanceTransactionAmount,
          feeAmount = balanceTransactionFee,
          currency = balanceTransactionCurrency,
          createdAt = createdAt
        )),
        wonBalanceTransactionAmount.map(amount => makeBalanceTransaction(amount = amount, currency = balanceTransactionCurrency, createdAt = wonBalanceTransactionCreatedAt.getOrElse(createdAt)))
      ).flatten
    )
  }

  def makeRichDispute(
    base: StripeDispute = makeDispute(),
    balanceTransactions: Seq[StripeBalanceTransaction] = Seq.empty
  ): RichStripeDispute = RichStripeDispute(
    base = base,
    balanceTransactions = balanceTransactions
  )

  def makeRichCharge2(
    amount: Long = 1000,
    currency: String = "usd",
    balanceTransactionAmount: Long = 1000,
    balanceTransactionFeeAmount: Long = 0,
    balanceTransactionCurrency: String = "usd",
    createdAt: Instant = Instant.now(),
    disputes: Seq[RichStripeDispute] = Seq.empty,
    refunds: Seq[RichStripeRefund] = Seq.empty,
  ): RichStripeCharge = {
    val bt = makeBalanceTransaction(
      id = s"bt_${genId()}",
      amount = balanceTransactionAmount,
      currency = balanceTransactionCurrency,
      feeAmount = balanceTransactionFeeAmount,
      netAmount = balanceTransactionAmount - balanceTransactionFeeAmount,
      createdAt = createdAt,
    )
    val charge = makeCharge(
      id = s"ch_${genId()}",
      amount = amount,
      currency = currency,
      balanceTransactionId = Some(bt.id),
      created = createdAt,
    )

    RichStripeCharge(
      base = charge,
      balanceTransaction = Some(bt),
      disputes = disputes,
      refunds = refunds,
    )
  }

  def makeCharge(
    id: String = s"ch_${genId()}",
    balanceTransactionId: Option[String] = None,
    customerId: Option[String] = Some("cus_1"),
    amount: Long = 1000,
    currency: String = "usd",
    description: Option[String] = None,
    disputed: Boolean = false,
    refunded: Boolean = false,
    amountRefunded: Option[Long] = None,
    paymentIntentId: Option[String] = None,
    created: Instant = Instant.now(),
    status: String = "succeeded",
    syncedAt: Instant = Instant.now()
  ): StripeCharge = StripeCharge(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    balanceTransactionId = balanceTransactionId,
    customerId = customerId,
    amount = amount,
    currency = currency,
    description = description,
    disputed = disputed,
    refunded = refunded,
    amountRefunded = amountRefunded,
    paymentIntentId = paymentIntentId,
    created = created,
    status = status,
    syncedAt = syncedAt
  )

  def makeRichCharge(
    base: StripeCharge = makeCharge(),
    balanceTransaction: Option[StripeBalanceTransaction] = None,
    disputes: Seq[RichStripeDispute] = Seq.empty,
    refunds: Seq[RichStripeRefund] = Seq.empty
  ): RichStripeCharge = RichStripeCharge(
    base = base,
    balanceTransaction = balanceTransaction,
    disputes = disputes,
    refunds = refunds
  )

  def makeBalanceTransaction(
    id: String = s"bt_${genId()}",
    amount: Long = 1000,
    currency: String = "usd",
    description: String = "charge",
    feeAmount: Long = 0,
    netAmount: Long = 1000,
    status: String = "available",
    `type`: String = "charge",
    source: Option[String] = None,
    createdAt: Instant = Instant.now(),
    syncedAt: Instant = Instant.now()
  ): StripeBalanceTransaction = StripeBalanceTransaction(
    stripeAccountId = "",
    liveMode = false,
    id = id,
    amount = amount,
    currency = currency,
    description = description,
    feeAmount = feeAmount,
    netAmount = netAmount,
    status = status,
    `type` = `type`,
    source = source,
    createdAt = createdAt,
    syncedAt = syncedAt
  )

  def makeMetronomeInvoice(
    id: String = s"invoice_${genId()}",
    environmentType: Option[String] = Some("PRODUCTION"),
    status: Option[String] = Some("FINALIZED"),
    total: Option[BigDecimal] = Some(BigDecimal(100)),
    creditTypeId: Option[String] = None,
    creditTypeName: Option[String] = Some("USD"),
    customerId: Option[String] = Some("cus_1"),
    planId: Option[String] = None,
    planName: Option[String] = None,
    contractId: Option[String] = None,
    billingProviderInvoiceId: Option[String] = None,
    billingProviderType: Option[String] = Some(MetronomeInvoice.BillingProviderType.STRIPE.toString),
    billingProviderInvoiceCreatedAt: Option[Instant] = None,
    billingProviderInvoiceExternalStatus: Option[String] = None,
    invoiceLabel: Option[String] = None,
    metadata: Option[String] = None,
    startTimestamp: Option[Instant] = None,
    endTimestamp: Option[Instant] = None,
    issuedAt: Option[Instant] = Some(Instant.now()),
    updatedAt: Option[Instant] = Some(Instant.now())
  ): MetronomeInvoice = await(metronomeInvoiceService.create(MetronomeInvoice(
    id = id,
    environmentType = environmentType,
    status = status,
    total = total,
    creditTypeId = creditTypeId,
    creditTypeName = creditTypeName,
    customerId = customerId,
    planId = planId,
    planName = planName,
    contractId = contractId,
    billingProviderInvoiceId = billingProviderInvoiceId,
    billingProviderType = billingProviderType,
    billingProviderInvoiceCreatedAt = billingProviderInvoiceCreatedAt,
    billingProviderInvoiceExternalStatus = billingProviderInvoiceExternalStatus,
    invoiceLabel = invoiceLabel,
    metadata = metadata,
    startTimestamp = startTimestamp,
    endTimestamp = endTimestamp,
    issuedAt = issuedAt,
    updatedAt = updatedAt
  )))

  def makeMetronomeLineItem(
    id: String = s"line_item_${genId()}",
    environmentType: Option[String] = Some("PRODUCTION"),
    invoiceId: Option[String] = Some("invoice_1"),
    creditGrantId: Option[String] = None,
    creditTypeId: Option[String] = None,
    creditTypeName: Option[String] = Some("USD"),
    name: Option[String] = Some("Line item"),
    quantity: Option[BigDecimal] = Some(BigDecimal(1)),
    total: Option[BigDecimal] = Some(BigDecimal(100)),
    commitId: Option[String] = None,
    productId: Option[String] = None,
    groupKey: Option[String] = None,
    groupValue: Option[String] = None,
    unitPrice: Option[BigDecimal] = Some(BigDecimal(100)),
    pricingGroupValues: Option[String] = None,
    metadata: Option[String] = None,
    subscriptionId: Option[String] = None,
    isProrated: Option[Boolean] = None,
    startingAt: Option[Instant] = None,
    endingBefore: Option[Instant] = None,
    updatedAt: Option[Instant] = Some(Instant.now())
  ): MetronomeLineItem = MetronomeLineItem(
    id = id,
    environmentType = environmentType,
    invoiceId = invoiceId,
    creditGrantId = creditGrantId,
    creditTypeId = creditTypeId,
    creditTypeName = creditTypeName,
    name = name,
    quantity = quantity,
    total = total,
    commitId = commitId,
    productId = productId,
    groupKey = groupKey,
    groupValue = groupValue,
    unitPrice = unitPrice,
    pricingGroupValues = pricingGroupValues,
    metadata = metadata,
    subscriptionId = subscriptionId,
    isProrated = isProrated,
    startingAt = startingAt,
    endingBefore = endingBefore,
    updatedAt = updatedAt
  )

  def makeMetronomeBreakdownInvoice(
    id: String = s"breakdown_${genId()}",
    environmentType: Option[String] = Some("PRODUCTION"),
    snapshotTimestamp: Option[Instant] = Some(Instant.now()),
    invoiceId: Option[String] = Some("invoice_1"),
    customerId: Option[String] = Some("cus_1"),
    transferId: Option[String] = None,
    creditTypeId: Option[String] = None,
    netPaymentTermDays: Option[Int] = None,
    creditTypeName: Option[String] = Some("USD"),
    subtotal: Option[BigDecimal] = Some(BigDecimal(100)),
    total: Option[BigDecimal] = Some(BigDecimal(100)),
    tpe: Option[String] = None,
    externalInvoice: Option[String] = None,
    planId: Option[String] = None,
    contractId: Option[String] = None,
    amendmentId: Option[String] = None,
    customFields: Option[String] = None,
    billableStatus: Option[String] = None,
    windowSize: Option[String] = None,
    metadata: Option[String] = None,
    issuedAt: Option[Instant] = None,
    invoiceStartTimestamp: Option[Instant] = None,
    invoiceEndTimestamp: Option[Instant] = None,
    breakdownStartTimestamp: Option[Instant] = None,
    breakdownEndTimestamp: Option[Instant] = None,
    updatedAt: Option[Instant] = Some(Instant.now())
  ): MetronomeBreakdownInvoice = MetronomeBreakdownInvoice(
    id = id,
    environmentType = environmentType,
    snapshotTimestamp = snapshotTimestamp,
    invoiceId = invoiceId,
    customerId = customerId,
    transferId = transferId,
    creditTypeId = creditTypeId,
    netPaymentTermDays = netPaymentTermDays,
    creditTypeName = creditTypeName,
    subtotal = subtotal,
    total = total,
    tpe = tpe,
    externalInvoice = externalInvoice,
    planId = planId,
    contractId = contractId,
    amendmentId = amendmentId,
    customFields = customFields,
    billableStatus = billableStatus,
    windowSize = windowSize,
    metadata = metadata,
    issuedAt = issuedAt,
    invoiceStartTimestamp = invoiceStartTimestamp,
    invoiceEndTimestamp = invoiceEndTimestamp,
    breakdownStartTimestamp = breakdownStartTimestamp,
    breakdownEndTimestamp = breakdownEndTimestamp,
    updatedAt = updatedAt
  )

  def makeMetronomeBreakdownLineItem(
    id: String = s"breakdown_line_item_${genId()}",
    environmentType: Option[String] = Some("PRODUCTION"),
    snapshotTimestamp: Option[Instant] = Some(Instant.now()),
    watermarkTimestamp: Option[Instant] = None,
    invoiceBreakdownId: Option[String] = Some("breakdown_1"),
    name: Option[String] = Some("Line item"),
    transferId: Option[String] = None,
    groupKey: Option[String] = None,
    groupValue: Option[String] = None,
    quantity: Option[BigDecimal] = Some(BigDecimal(1)),
    total: Option[BigDecimal] = Some(BigDecimal(100)),
    unitPrice: Option[BigDecimal] = Some(BigDecimal(100)),
    productId: Option[String] = None,
    productType: Option[String] = None,
    creditTypeId: Option[String] = None,
    creditTypeName: Option[String] = Some("USD"),
    commitId: Option[String] = None,
    commitSegmentId: Option[String] = None,
    commitType: Option[String] = None,
    subscriptionId: Option[String] = None,
    isProrated: Option[Boolean] = None,
    lineItemId: Option[String] = None,
    lineItemType: Option[String] = None,
    customFields: Option[String] = None,
    pricingGroupValues: Option[String] = None,
    presentationGroupValues: Option[String] = None,
    billableMetricId: Option[String] = None,
    metadata: Option[String] = None,
    breakdownStartTimestamp: Option[Instant] = None,
    breakdownEndTimestamp: Option[Instant] = None,
    updatedAt: Option[Instant] = Some(Instant.now())
  ): MetronomeBreakdownLineItem = MetronomeBreakdownLineItem(
    id = id,
    environmentType = environmentType,
    snapshotTimestamp = snapshotTimestamp,
    watermarkTimestamp = watermarkTimestamp,
    invoiceBreakdownId = invoiceBreakdownId,
    name = name,
    transferId = transferId,
    groupKey = groupKey,
    groupValue = groupValue,
    quantity = quantity,
    total = total,
    unitPrice = unitPrice,
    productId = productId,
    productType = productType,
    creditTypeId = creditTypeId,
    creditTypeName = creditTypeName,
    commitId = commitId,
    commitSegmentId = commitSegmentId,
    commitType = commitType,
    subscriptionId = subscriptionId,
    isProrated = isProrated,
    lineItemId = lineItemId,
    lineItemType = lineItemType,
    customFields = customFields,
    pricingGroupValues = pricingGroupValues,
    presentationGroupValues = presentationGroupValues,
    billableMetricId = billableMetricId,
    metadata = metadata,
    breakdownStartTimestamp = breakdownStartTimestamp,
    breakdownEndTimestamp = breakdownEndTimestamp,
    updatedAt = updatedAt
  )

  def makeRichMetronomeBreakdownInvoice(
    base: MetronomeBreakdownInvoice = makeMetronomeBreakdownInvoice(),
    lineItems: Seq[MetronomeBreakdownLineItem] = Seq.empty,
  ): RichMetronomeBreakdownInvoice = RichMetronomeBreakdownInvoice(
    base = base,
    lineItems = lineItems,
  )

  def makeRichMetronomeInvoice(
    base: MetronomeInvoice = makeMetronomeInvoice(),
    lineItems: Seq[MetronomeLineItem] = Seq.empty,
    breakdownInvoice: Option[RichMetronomeBreakdownInvoice] = None,
  ): RichMetronomeInvoice = RichMetronomeInvoice(
    base = base,
    lineItems = lineItems,
    breakdownInvoice = breakdownInvoice,
  )

  def makeMetronomeDraftInvoice(
    metronomeMetadataId: Option[String] = None,
    id: String = s"draft_invoice_${genId()}",
    environmentType: Option[String] = Some("PRODUCTION"),
    snapshotTime: Option[Instant] = Some(Instant.now()),
    status: Option[String] = Some("DRAFT"),
    total: Option[BigDecimal] = Some(BigDecimal(100)),
    creditTypeId: Option[String] = None,
    creditTypeName: Option[String] = Some("USD"),
    customerId: Option[String] = Some("cus_1"),
    planId: Option[String] = None,
    planName: Option[String] = None,
    contractId: Option[String] = None,
    billableStatus: Option[String] = None,
    billingProviderInvoiceId: Option[String] = None,
    billingProviderInvoiceCreatedAt: Option[Instant] = None,
    label: Option[String] = None,
    startTimestamp: Option[Instant] = None,
    endTimestamp: Option[Instant] = None,
    updatedAt: Option[Instant] = Some(Instant.now())
  ): MetronomeDraftInvoice = {
    await(metronomeDraftInvoiceService.create(MetronomeDraftInvoice(
      metronomeMetadataId = metronomeMetadataId,
      id = id,
      environmentType = environmentType,
      snapshotTime = snapshotTime,
      status = status,
      total = total,
      creditTypeId = creditTypeId,
      creditTypeName = creditTypeName,
      customerId = customerId,
      planId = planId,
      planName = planName,
      contractId = contractId,
      billableStatus = billableStatus,
      billingProviderInvoiceId = billingProviderInvoiceId,
      billingProviderInvoiceCreatedAt = billingProviderInvoiceCreatedAt,
      label = label,
      startTimestamp = startTimestamp,
      endTimestamp = endTimestamp,
      updatedAt = updatedAt
    )))
  }

  def makeMetronomeDraftLineItem(
    metronomeMetadataId: Option[String] = None,
    id: String = s"draft_line_item_${genId()}",
    environmentType: Option[String] = Some("PRODUCTION"),
    snapshotTime: Option[Instant] = Some(Instant.now()),
    invoiceId: Option[String] = Some("draft_invoice_1"),
    creditGrantId: Option[String] = None,
    creditTypeId: Option[String] = None,
    creditTypeName: Option[String] = Some("USD"),
    name: Option[String] = Some("Line item"),
    quantity: Option[BigDecimal] = Some(BigDecimal(1)),
    total: Option[BigDecimal] = Some(BigDecimal(100)),
    commitId: Option[String] = None,
    productId: Option[String] = None,
    groupKey: Option[String] = None,
    groupValue: Option[String] = None,
    unitPrice: Option[BigDecimal] = Some(BigDecimal(100)),
    pricingGroupValues: Option[String] = None,
    subscriptionId: Option[String] = None,
    isProrated: Option[Boolean] = None,
    metadata: Option[String] = None,
    startingAt: Option[Instant] = None,
    endingBefore: Option[Instant] = None,
    updatedAt: Option[Instant] = Some(Instant.now())
  ): MetronomeDraftLineItem = MetronomeDraftLineItem(
    metronomeMetadataId = metronomeMetadataId,
    id = id,
    environmentType = environmentType,
    snapshotTime = snapshotTime,
    invoiceId = invoiceId,
    creditGrantId = creditGrantId,
    creditTypeId = creditTypeId,
    creditTypeName = creditTypeName,
    name = name,
    quantity = quantity,
    total = total,
    commitId = commitId,
    productId = productId,
    groupKey = groupKey,
    groupValue = groupValue,
    unitPrice = unitPrice,
    pricingGroupValues = pricingGroupValues,
    subscriptionId = subscriptionId,
    isProrated = isProrated,
    metadata = metadata,
    startingAt = startingAt,
    endingBefore = endingBefore,
    updatedAt = updatedAt
  )

  def makeMetronomeBreakdownDraftInvoice(
    id: String = s"breakdown_draft_${genId()}",
    environmentType: Option[String] = Some("PRODUCTION"),
    snapshotTimestamp: Option[Instant] = Some(Instant.now()),
    invoiceId: Option[String] = Some("draft_invoice_1"),
    customerId: Option[String] = Some("cus_1"),
    transferId: Option[String] = None,
    creditTypeId: Option[String] = None,
    netPaymentTermDays: Option[Int] = None,
    creditTypeName: Option[String] = Some("USD"),
    subtotal: Option[BigDecimal] = Some(BigDecimal(100)),
    total: Option[BigDecimal] = Some(BigDecimal(100)),
    tpe: Option[String] = None,
    externalInvoice: Option[String] = None,
    planId: Option[String] = None,
    contractId: Option[String] = None,
    amendmentId: Option[String] = None,
    customFields: Option[String] = None,
    billableStatus: Option[String] = None,
    windowSize: Option[String] = None,
    metadata: Option[String] = None,
    issuedAt: Option[Instant] = None,
    invoiceStartTimestamp: Option[Instant] = None,
    invoiceEndTimestamp: Option[Instant] = None,
    breakdownStartTimestamp: Option[Instant] = None,
    breakdownEndTimestamp: Option[Instant] = None,
    updatedAt: Option[Instant] = Some(Instant.now())
  ): MetronomeBreakdownDraftInvoice = MetronomeBreakdownDraftInvoice(
    id = id,
    environmentType = environmentType,
    snapshotTimestamp = snapshotTimestamp,
    invoiceId = invoiceId,
    customerId = customerId,
    transferId = transferId,
    creditTypeId = creditTypeId,
    netPaymentTermDays = netPaymentTermDays,
    creditTypeName = creditTypeName,
    subtotal = subtotal,
    total = total,
    tpe = tpe,
    externalInvoice = externalInvoice,
    planId = planId,
    contractId = contractId,
    amendmentId = amendmentId,
    customFields = customFields,
    billableStatus = billableStatus,
    windowSize = windowSize,
    metadata = metadata,
    issuedAt = issuedAt,
    invoiceStartTimestamp = invoiceStartTimestamp,
    invoiceEndTimestamp = invoiceEndTimestamp,
    breakdownStartTimestamp = breakdownStartTimestamp,
    breakdownEndTimestamp = breakdownEndTimestamp,
    updatedAt = updatedAt
  )

  def makeMetronomeBreakdownDraftLineItem(
    id: String = s"breakdown_draft_line_item_${genId()}",
    environmentType: Option[String] = Some("PRODUCTION"),
    snapshotTimestamp: Option[Instant] = Some(Instant.now()),
    watermarkTimestamp: Option[Instant] = None,
    invoiceBreakdownId: Option[String] = Some("breakdown_draft_1"),
    name: Option[String] = Some("Line item"),
    transferId: Option[String] = None,
    groupKey: Option[String] = None,
    groupValue: Option[String] = None,
    quantity: Option[BigDecimal] = Some(BigDecimal(1)),
    total: Option[BigDecimal] = Some(BigDecimal(100)),
    unitPrice: Option[BigDecimal] = Some(BigDecimal(100)),
    productId: Option[String] = None,
    productType: Option[String] = None,
    creditTypeId: Option[String] = None,
    creditTypeName: Option[String] = Some("USD (cents)"),
    commitId: Option[String] = None,
    commitSegmentId: Option[String] = None,
    commitType: Option[String] = None,
    subscriptionId: Option[String] = None,
    isProrated: Option[Boolean] = None,
    lineItemId: Option[String] = None,
    lineItemType: Option[String] = None,
    customFields: Option[String] = None,
    pricingGroupValues: Option[String] = None,
    presentationGroupValues: Option[String] = None,
    billableMetricId: Option[String] = None,
    metadata: Option[String] = None,
    breakdownStartTimestamp: Option[Instant] = None,
    breakdownEndTimestamp: Option[Instant] = None,
    updatedAt: Option[Instant] = Some(Instant.now())
  ): MetronomeBreakdownDraftLineItem = MetronomeBreakdownDraftLineItem(
    id = id,
    environmentType = environmentType,
    snapshotTimestamp = snapshotTimestamp,
    watermarkTimestamp = watermarkTimestamp,
    invoiceBreakdownId = invoiceBreakdownId,
    name = name,
    transferId = transferId,
    groupKey = groupKey,
    groupValue = groupValue,
    quantity = quantity,
    total = total,
    unitPrice = unitPrice,
    productId = productId,
    productType = productType,
    creditTypeId = creditTypeId,
    creditTypeName = creditTypeName,
    commitId = commitId,
    commitSegmentId = commitSegmentId,
    commitType = commitType,
    subscriptionId = subscriptionId,
    isProrated = isProrated,
    lineItemId = lineItemId,
    lineItemType = lineItemType,
    customFields = customFields,
    pricingGroupValues = pricingGroupValues,
    presentationGroupValues = presentationGroupValues,
    billableMetricId = billableMetricId,
    metadata = metadata,
    breakdownStartTimestamp = breakdownStartTimestamp,
    breakdownEndTimestamp = breakdownEndTimestamp,
    updatedAt = updatedAt
  )

  def makeRichMetronomeBreakdownDraftInvoice(
    base: MetronomeBreakdownDraftInvoice = makeMetronomeBreakdownDraftInvoice(),
    lineItems: Seq[MetronomeBreakdownDraftLineItem] = Seq.empty,
  ): RichMetronomeBreakdownDraftInvoice = RichMetronomeBreakdownDraftInvoice(
    base = base,
    lineItems = lineItems,
  )

  def makeRichMetronomeDraftInvoice(
    base: MetronomeDraftInvoice = makeMetronomeDraftInvoice(),
    lineItems: Seq[MetronomeDraftLineItem] = Seq.empty,
    breakdownInvoice: Option[RichMetronomeBreakdownDraftInvoice] = None,
  ): RichMetronomeDraftInvoice = RichMetronomeDraftInvoice(
    base = base,
    lineItems = lineItems,
    breakdownInvoice = breakdownInvoice,
  )
}
