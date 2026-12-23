package controllers

import database.services.UserService.UsernameAlreadyExistingException
import customer.{CustomerDatabaseProvisioner, CustomerRouter, CustomerServices}
import database.models.main.CustomerDatabase
import database.models.stripe.StripeAccount
import database.services.{OrganizationService, StripeAccountOwnerService, UserService}
import framework.*
import framework.Helpers.{makeValidationException, queueBootstrapJobs}
import givers.form.Form
import givers.form.Mappings.text
import org.jobrunr.scheduling.JobRequestScheduler
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import play.api.Logger
import play.api.libs.json.{JsValue, Json}
import play.api.mvc.{Action, AnyContent}
import services.StripeApiKeyVerifier
import services.StripeApiKeyVerifier.VerifiedApiKey

import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Failure

object AuthController {
  case class LoginData(
    username: String,
    password: String,
  )

  val LOGIN_FORM: Form[LoginData] = Form(
    "validation.login",
    LoginData.apply,
    Tuples.to[LoginData],
    "username" -> text(allowEmpty = false),
    "password" -> text(allowEmpty = false),
  )

  case class RegisterData(
    username: String,
    password: String,
    stripeApiKey: String
  )

  val REGISTER_FORM: Form[RegisterData] = Form(
    "validation.register",
    RegisterData.apply,
    Tuples.to[RegisterData],
    "username" -> text(allowEmpty = false),
    "password" -> text(allowEmpty = false),
    "stripeApiKey" -> text(allowEmpty = false),
  )
}

@Singleton
class AuthController @Inject() (
  userService: UserService,
  organizationService: OrganizationService,
  customerRouter: CustomerRouter,
  customerDatabaseProvisioner: CustomerDatabaseProvisioner,
  config: PlayConfig,
  stripeApiKeyVerifier: StripeApiKeyVerifier,
  jobScheduler: JobRequestScheduler,
  cc: ControllerComponents
)(implicit ec: ExecutionContext)
    extends BaseController(cc) {
  import AuthController.*

  private val logger = Logger(getClass)

  def login(redirectPath: Option[String]): Action[AnyContent] = async() { implicit req =>
    if (config.IS_SAAS) {
      Future(Ok(views.html.auth.login(redirectPath.getOrElse("/"))))
    } else for {
      users <- userService.getAll()
      accounts <- customerRouter.getDefault().stripeAccountService.getAll()
    } yield {
      if (users.isEmpty && accounts.isEmpty) {
        Redirect(routes.AuthController.register().url)
      } else {
        Ok(views.html.auth.login(redirectPath.getOrElse("/")))
      }
    }
  }

  def doLogin(): Action[JsValue] = async(parse.json) { implicit req =>
    val data = LOGIN_FORM.bindFromRequest().get

    for {
      user <- userService
        .getByUsername(data.username)
        .map(_.getOrElse { throw makeValidationException("validation.login.username.error.notExist") })
      _ = if (user.hashedPassword.isEmpty || !new BCryptPasswordEncoder().matches(data.password, user.hashedPassword.get)) {
        throw makeValidationException("validation.login.password.error.invalid")
      }
      organization <- organizationService.getByUserId(user.id).map(_.getOrElse { throw new UnauthorizedException })
      customer <- customerRouter.getByOrganizationId(organization.id).map(_.getOrElse { throw new CustomerDatabaseUnavailableException })
      stripeAccounts <- customer.stripeAccountService.getAll()
    } yield {

      val result = setLoggedInUser(Ok(Json.obj()), user)

      if (stripeAccounts.size == 1 && (stripeAccounts.head.liveModeEnabled || stripeAccounts.head.testModeEnabled)) {
        setStripeAccountAndMode(
          result = result,
          stripeAccountId = stripeAccounts.head.id,
          liveMode = if (stripeAccounts.head.liveModeEnabled) {
            true
          } else if (stripeAccounts.head.testModeEnabled) {
            false
          } else {
            throw new RuntimeException("No stripe account api key")
          },
          overwrite = false
        )
      } else {
        result
      }
    }
  }

  def register(): Action[AnyContent] = async() { implicit req =>
    Future(Ok(views.html.auth.register()))
  }

  def doRegister(): Action[JsValue] = async(parse.json) { implicit req =>
    val data = REGISTER_FORM.bindFromRequest().get
    val organizationId = OrganizationService.generateId()

    for {
      _ <- if (config.IS_SAAS) { Future.successful(()) } else { validateNotAlreadySetup() }
      verified <- stripeApiKeyVerifier.verify(data.stripeApiKey)
      (organization, user) <- organizationService
        .createWithOwner(
          OrganizationService.CreateData(
            id = organizationId,
            name = verified.name,
            username = data.username,
            password = data.password,
            databaseServerId = None,
            databaseName = Option.when(config.IS_SAAS) { CustomerDatabaseProvisioner.makeDatabaseName(organizationId) },
            databaseStatus = if (config.IS_SAAS) { CustomerDatabase.Status.Creating } else { CustomerDatabase.Status.Ready },
            stripeAccountId = Some(verified.stripeAccountId)
          )
        )
        .recover {
          case UsernameAlreadyExistingException =>
            throw makeValidationException("validation.register.username.error.alreadyExists")
          case StripeAccountOwnerService.OwnedByAnotherOrganizationException =>
            throw makeValidationException("validation.addNewApiKey.apiKey.error.ownedByAnotherOrganization")
        }
      stripeAccount <- if (config.IS_SAAS) {
        provision(organization.id, verified)
      } else {
        saveStripeAccount(customerRouter.getDefault(), verified)
      }
    } yield {
      queueBootstrapJobs(jobScheduler, organization.id)
      setStripeAccountAndMode(
        result = setLoggedInUser(Ok(Json.obj()), user),
        stripeAccountId = stripeAccount.id,
        liveMode = if (stripeAccount.liveModeEnabled) {
          true
        } else if (stripeAccount.testModeEnabled) {
          false
        } else {
          throw new RuntimeException("No stripe account api key")
        },
      )
    }
  }

  private def validateNotAlreadySetup(): Future[Unit] = {
    for {
      users <- userService.getAll()
      stripeAccounts <- customerRouter.getDefault().stripeAccountService.getAll()
    } yield {
      if (stripeAccounts.nonEmpty || users.nonEmpty) {
        throw makeValidationException("validation.register.error.alreadySetup")
      }
    }
  }

  private def provision(organizationId: String, verified: VerifiedApiKey): Future[StripeAccount] = {
    customerDatabaseProvisioner
      .provision(organizationId)
      .flatMap { customer => saveStripeAccount(customer, verified) }
      .recoverWith { case e: Exception =>
        logger.error(s"Unable to set up the database of $organizationId", e)
        customerDatabaseProvisioner.discard(organizationId).transform { result =>
          result.failed.foreach { discardError => logger.error(s"Unable to discard $organizationId", discardError) }
          Failure(makeValidationException("validation.register.error.unableToSetUp"))
        }
      }
  }

  private def saveStripeAccount(customer: CustomerServices, verified: VerifiedApiKey): Future[StripeAccount] = {
    customer.stripeAccountService.upsert(
      id = verified.stripeAccountId,
      name = verified.name,
      defaultCurrency = verified.defaultCurrency,
      isLivemode = verified.liveMode,
      apiKey = verified.apiKey
    )
  }

  def logout(): Action[AnyContent] = async() { implicit req =>
    Future(clearLoggedInUser(Redirect("/")))
  }

  def selectStripeAccount(): Action[AnyContent] = authenticatedNoStripeAccount() { implicit req =>
    Future(Ok(views.html.selectStripeAccount()))
  }

  def switchStripeAccount(accountId: String, mode: String): Action[AnyContent] = authenticatedNoStripeAccount() { implicit req =>
    for {
      account <- req.customer.stripeAccountService.getById(accountId).map(_.get)
      currencies <- req.customer.journalEntryService.getAllCurrencies(account.id, mode == "live")
    } yield {
      if (mode == "live") {
        if (!account.liveModeEnabled) { throw NotFoundException() }
      } else if (mode == "test") {
        if (!account.testModeEnabled) { throw NotFoundException() }
      } else {
        throw NotFoundException()
      }

      setCurrency(
        result = setStripeAccountAndMode(
          result = Redirect("/"),
          stripeAccountId = account.id,
          liveMode = mode == "live"
        ),
        currency = req.currencyOpt.filter(currencies.contains).getOrElse(account.defaultCurrency)
      )
    }
  }
}
