package controllers

import customer.{CustomerRouter, CustomerServices}
import database.services.{StripeAccountOwnerService, UserService}
import framework.Helpers.{makeValidationException, queueBootstrapJobs}
import framework.*
import givers.form.{Form, ValidationException}
import givers.form.Mappings.{boolean, text}
import org.jobrunr.scheduling.JobRequestScheduler
import play.api.libs.json.{JsNull, JsValue, Json}
import play.api.mvc.AnyContent
import services.MetronomeDataExportPostgresUserService.METRONOME_DATA_EXPORT_SCHEMA_NAME
import services.{MetronomeDataExportPostgresUserService, StripeApiKeyVerifier, StripeService}

import java.net.URI
import javax.inject.*
import scala.concurrent.{ExecutionContext, Future}

object SettingsController {
  case class AddNewApiKeyData(
    apiKey: String
  )

  val ADD_NEW_API_KEY_FORM: Form[AddNewApiKeyData] = Form(
    "validation.get",
    AddNewApiKeyData.apply,
    Tuples.to[AddNewApiKeyData],
    "apiKey" -> text(allowEmpty = false),
  )

  case class RemoveApiKeyData(
    stripeAccountId: String,
    liveMode: Boolean
  )

  val REMOVE_API_KEY_FORM: Form[RemoveApiKeyData] = Form(
    "validation.get",
    RemoveApiKeyData.apply,
    Tuples.to[RemoveApiKeyData],
    "stripeAccountId" -> text(allowEmpty = false),
    "liveMode" -> boolean,
  )
}

@Singleton
class SettingsController @Inject() (
  userService: UserService,
  stripeService: StripeService,
  customerRouter: CustomerRouter,
  stripeAccountOwnerService: StripeAccountOwnerService,
  stripeApiKeyVerifier: StripeApiKeyVerifier,
  jobScheduler: JobRequestScheduler,
  config: PlayConfig,
  cc: ControllerComponents
)(implicit ec: ExecutionContext) extends BaseController(cc) {
  import SettingsController.*

  def index(): play.api.mvc.Action[AnyContent] = authenticated() { implicit req =>
    Future(Ok(views.html.dashboard.settings()))
  }

  private def supportsMetronome(customer: CustomerServices): Boolean = customer.eq(customerRouter.getDefault())

  def loadStripeAccounts(): play.api.mvc.Action[JsValue] = authenticatedNoStripeAccount(parse.json) { implicit req =>
    for {
      stripeAccounts <- req.customer.stripeAccountService.getAll()
    } yield {
      Ok(Json.obj(
        "stripeAccounts" -> stripeAccounts.map(_.toJson())
      ))
    }
  }

  def loadMetronomeDataExportDetail(): play.api.mvc.Action[JsValue] = authenticatedNoStripeAccount(parse.json) { implicit req =>
    if (!supportsMetronome(req.customer)) {
      Future(Ok(Json.obj("metronomeDataExportDetail" -> JsNull)))
    } else for {
      detail <- req.customer.metronomeDataExportPostgresUserService.getMetronomeDataExportDetail()
    } yield {
      Ok(Json.obj(
        "metronomeDataExportDetail" -> detail.toJson()
      ))
    }
  }

  def generateNewMetronomeDataExportPassword(): play.api.mvc.Action[JsValue] = authenticatedNoStripeAccount(parse.json) { implicit req =>
    if (config.IS_PUBLIC_DEMO) {
      throw makeValidationException("validation.generateNewMetronomeDataExportPassword.error.forbiddenInDemoMode")
    }

    if (!supportsMetronome(req.customer)) {
      throw new NotFoundException
    }

    for {
      newPassword <- req.customer.metronomeDataExportPostgresUserService.resetPassword()
    } yield {
      Ok(Json.obj("newPassword" -> newPassword))
    }
  }

  def addNewApiKey(): play.api.mvc.Action[JsValue] = authenticated(parse.json) { implicit req =>
    val data = ADD_NEW_API_KEY_FORM.bindFromRequest().get

    for {
      verified <- stripeApiKeyVerifier.verify(data.apiKey)
      _ <- stripeAccountOwnerService.claim(verified.stripeAccountId, req.organization.id).recover {
        case StripeAccountOwnerService.OwnedByAnotherOrganizationException =>
          throw makeValidationException("validation.addNewApiKey.apiKey.error.ownedByAnotherOrganization")
      }
      stripeAccount <- req.customer.stripeAccountService.upsert(
        id = verified.stripeAccountId,
        name = verified.name,
        defaultCurrency = verified.defaultCurrency,
        isLivemode = verified.liveMode,
        apiKey = verified.apiKey
      )
    } yield {
      queueBootstrapJobs(jobScheduler, req.organization.id)
      Ok(Json.obj(
        "stripeAccount" -> stripeAccount.toJson(),
      ))
    }
  }

  def removeApiKey(): play.api.mvc.Action[JsValue] = authenticated(parse.json) { implicit req =>
    val data = REMOVE_API_KEY_FORM.bindFromRequest().get

    for {
      hasCredential <- req.customer.stripeAccountService.removeCredential(data.stripeAccountId, data.liveMode)
      _ <- if (hasCredential) {
        Future.successful(())
      } else {
        stripeAccountOwnerService.release(data.stripeAccountId, req.organization.id)
      }
    } yield {
      Ok(Json.obj())
    }
  }

  def loadCurrencies(): play.api.mvc.Action[AnyContent] = authenticated() { implicit req =>
    req.customer.journalEntryService.getAllCurrencies(req.stripeAccountId, req.liveMode).map { currencies =>
      Ok(Json.obj("currencies" -> (currencies ++ Seq(req.currentStripeAccount.stripeAccount.defaultCurrency)).sorted))
    }
  }

  def switchCurrency(currency: String, redirectUrl: Option[String]): play.api.mvc.Action[AnyContent] = authenticated() { implicit req =>
    Future(setCurrency(
      Redirect(redirectUrl.getOrElse("/")),
      currency
    ))
  }
}
