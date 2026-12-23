package services

import framework.ExternalServiceException
import framework.Helpers.makeValidationException
import play.api.libs.json.Json

import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}

object StripeApiKeyVerifier {
  case class VerifiedApiKey(
    stripeAccountId: String,
    name: String,
    defaultCurrency: String,
    liveMode: Boolean,
    apiKey: String
  )
}

@Singleton
class StripeApiKeyVerifier @Inject() (
  stripeService: StripeService
)(implicit ec: ExecutionContext) {
  import StripeApiKeyVerifier.*

  def verify(apiKey: String): Future[VerifiedApiKey] = {
    for {
      account <- stripeService.getAccount(apiKey)
        .map {
          case Some(account) => account
          case None => throw makeValidationException("validation.addNewApiKey.apiKey.error.invalid")
        }
        .recover { case e: ExternalServiceException =>
          val json = Json.parse(e.message)
          throw makeValidationException("validation.addNewApiKey.apiKey.error.externalError", (json \ "error" \ "message").as[String])
        }
      balance <- stripeService.getBalance(apiKey)
        .map {
          case Some(balance) => balance
          case None => throw makeValidationException("validation.addNewApiKey.apiKey.error.invalid")
        }
    } yield {
      val id = (account \ "id").as[String]
      VerifiedApiKey(
        stripeAccountId = id,
        name = (account \ "settings" \ "dashboard" \ "display_name").asOpt[String]
          .orElse((account \ "business_profile" \ "name").asOpt[String])
          .getOrElse(id),
        defaultCurrency = (account \ "default_currency").as[String],
        liveMode = (balance \ "livemode").as[Boolean],
        apiKey = apiKey
      )
    }
  }
}
