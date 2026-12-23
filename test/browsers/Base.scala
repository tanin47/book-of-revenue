package browsers

import base.Base.IS_MAC
import database.models.main.User
import database.models.stripe.StripeAccount
import framework.Instant.MockedTimeChangeListener
import framework.{BaseController, Instant}
import org.openqa.selenium.*
import org.openqa.selenium.chrome.{ChromeDriver, ChromeOptions}
import org.openqa.selenium.interactions.Actions
import org.openqa.selenium.logging.{LogType, LoggingPreferences}
import org.openqa.selenium.support.ui.{ExpectedConditions, Select, WebDriverWait}
import play.api.mvc.{DefaultSessionCookieBaker, Session}
import play.api.test.TestServer

import java.util.logging.Level
import scala.jdk.CollectionConverters.ListHasAsScala

trait Base extends base.Base with MockedTimeChangeListener {
  lazy val webDriver: ChromeDriver = {
    val options = new ChromeOptions()
    sys.env.get("CHROME_PATH").filter(_.nonEmpty).foreach { path => options.setBinary(path) }
    if (sys.env.get("HEADLESS").contains("true")) {
      options.addArguments("--headless")
      println("Running Chrome in the headless mode")
    }

    options.addArguments("--guest")
    options.addArguments("--disable-extensions")
    options.addArguments("--disable-web-security")
    options.addArguments("--window-size=1280,800")
    options.addArguments("--disable-dev-shm-usage")
    options.addArguments("--disable-smooth-scrolling")

    val logPrefs = new LoggingPreferences()
    logPrefs.enable(LogType.BROWSER, Level.ALL)
    options.setCapability("goog:loggingPrefs", logPrefs)

    new ChromeDriver(options)
  }

  lazy val testServer: TestServer = TestServer(
    port = base.Base.PORT,
    application = app
  )

  var user: User = scala.compiletime.uninitialized

  def mockedTimeChanged(time: Instant): Unit = {
    webDriver.executeCdpCommand(
      "Page.addScriptToEvaluateOnNewDocument",
      java.util.Map.of(
        "source",
        s"""
           |if (!window.OriginalDate) {
           |  window.OriginalDate = Date;
           |}
           |
           |Date = function(...args) {
           |  if (args.length === 0) {
           |    return new window.OriginalDate(${time.toEpochMilli});
           |  } else {
           |    return new window.OriginalDate(...args);
           |  }
           |};
           |Date.now = function() { return ${time.toEpochMilli} };
           |Date.UTC = window.OriginalDate.UTC;
           |""".stripMargin,
    ))
  }

  override def beforeEach(): Unit = {
    Instant.mockedTimeChangedListener = Some(this)
    super.beforeEach()

    user = makeUser()

    go("/")
    webDriver.manage().deleteAllCookies()
  }

  override def afterEach(): Unit = {
    Instant.mockedTimeChangedListener = None
    super.afterEach()
  }

  override def beforeAll(): Unit = {
    super.beforeAll()
    testServer.start()
  }

  override def afterAll(): Unit = {
    webDriver.close()
    testServer.stop()
    super.afterAll()
  }

  def waitForFullyLoadedPage(): Unit = {
    waitUntil {
      try {
        val loaded = webDriver.executeScript("return IS_PAGE_FULLY_LOADED_FOR_TEST")
        loaded != null && loaded.asInstanceOf[Boolean]
      } catch {
        case _: JavascriptException => false
      }
    }
  }

  def go(pathOrUrl: String, skipFullLoadedCheck: Boolean = false): Unit = {
    webDriver.get(s"http://localhost:${base.Base.PORT}$pathOrUrl")

    if (!skipFullLoadedCheck) {
      waitForFullyLoadedPage()
    }
  }

  def clearLoggedInUserCookies(): Unit = {
    go("/")

    webDriver.manage().deleteAllCookies()
  }

  def setLoggedInUserCookies(user: User, stripeAccount: Option[StripeAccount]): Unit = {
    go("/")

    val sessionCookieBaker = app.injector.instanceOf[DefaultSessionCookieBaker]

    val cookies = Seq(
      sessionCookieBaker.encodeAsCookie(
        new Session(
          Map(
            BaseController.USER_ID_SESSION_KEY -> user.id,
            BaseController.CURRENCY_SESSION_KEY -> "usd"
          ) ++ stripeAccount.toList.flatMap { stripeAccount =>
            Seq(
              BaseController.STRIPE_ACCOUNT_ID_SESSION_KEY -> stripeAccount.id,
              BaseController.STRIPE_MODE_SESSION_KEY -> (if (stripeAccount.liveModeEnabled) { "live" } else { "test" })
            )
          }
        )
      )
    )

    cookies
      .foreach { cookie =>
        webDriver
          .manage()
          .addCookie(new Cookie(cookie.name, cookie.value))
      }
  }

  // See why: https://tanin.nanakorn.com/set-up-intellij-to-run-scalatests-funspec/
  def it(name: String, user: => User, stripeAccount: => StripeAccount = stripeAccount)(fn: => Any): Unit = it(name) {
    setLoggedInUserCookies(user, Some(stripeAccount))

    fn
  }

  def fill(cssSelector: String, text: String): Unit = {
    val el = elem(cssSelector)

    el.sendKeys(
      if (IS_MAC) { Keys.COMMAND }
      else { Keys.CONTROL },
      "a"
    )
    el.sendKeys(Keys.BACK_SPACE)

    Thread.sleep(10)
    el.sendKeys(text)
  }

  def tid(dataTestId: String): String = s"[data-test-id='$dataTestId']"

  def click(cssSelector: String): Unit = {
    val el = elem(cssSelector)
    el.click()
  }

  def hover(cssSelector: String, dx: Int, dy: Int): Unit = {
    val elementToHover = elem(cssSelector)
    var actions = new Actions(webDriver)
    actions.moveToElement(elementToHover).moveByOffset(dx, dy).click().perform()
  }

  def select(cssSelector: String, label: String): Unit = {
    val el = elem(cssSelector)

    val select = new Select(el)
    select.selectByVisibleText(label)
  }

  private def getElem(cssSelector: String, checkDisplay: Boolean): Option[WebElement] = {
    val elems = webDriver.findElements(By.cssSelector(cssSelector)).asScala.toList

    if (checkDisplay) {
      elems.find(_.isDisplayed)
    } else {
      elems.headOption
    }
  }

  def elem(cssSelector: String, checkDisplay: Boolean = true): WebElement = {
    waitUntil { getElem(cssSelector, checkDisplay).isDefined }
    getElem(cssSelector, checkDisplay).get
  }

  def hasElem(cssSelector: String, checkDisplay: Boolean = true): Boolean = {
    getElem(cssSelector, checkDisplay).isDefined
  }

  def elems(cssSelector: String, checkDisplay: Boolean = true): Seq[WebElement] = {
    waitUntil { getElem(cssSelector, checkDisplay).isDefined }
    webDriver.findElements(By.cssSelector(cssSelector)).asScala.toList
  }

  def getUrl(): String = {
    webDriver.getCurrentUrl
  }

  def getPath(): String = {
    getUrl().substring(s"http://localhost:${base.Base.PORT}".length)
  }

  def getLoggedInUserId(): Option[String] = {
    waitForFullyLoadedPage()
    val result = webDriver.executeScript("""
                                           |try {
                                           |  if (LOGGED_IN_USER) {
                                           |    return LOGGED_IN_USER.id
                                           |  } else {
                                           |    return null
                                           |  }
                                           |} catch (e) {
                                           |  return null
                                           |}
                                           |""".stripMargin)
    Option(result.asInstanceOf[String])
  }

  def checkErrorPanel(errors: String*): Unit = {
    elems(Seq(tid("error-panel"), "p").mkString(" ")).map(_.getText.trim) should be(errors)
  }

  def enableCursor(): Unit = {
    webDriver.executeScript(
      """
        |var seleniumCursor = document.createElement('div');
        |      seleniumCursor.id = 'selenium-visual-cursor';
        |      seleniumCursor.style.position = 'absolute';
        |      seleniumCursor.style.zIndex = '99999';
        |      seleniumCursor.style.width = '12px';
        |      seleniumCursor.style.height = '12px';
        |      seleniumCursor.style.background = 'red';
        |      seleniumCursor.style.borderRadius = '50%';
        |      seleniumCursor.style.pointerEvents = 'none'; // Prevents it from interfering with clicks
        |      document.body.appendChild(seleniumCursor);
        |
        |      document.addEventListener('mousemove', function(e) {
        |          seleniumCursor.style.left = e.pageX + 'px';
        |          seleniumCursor.style.top = e.pageY + 'px';
        |      });
        |""".stripMargin
    )
  }

  def acceptConfirmDialog(): Unit = {
    val wait = new WebDriverWait(webDriver, java.time.Duration.ofSeconds(10))
    val confirm = wait.until(ExpectedConditions.alertIsPresent)
    confirm.accept()
  }
}
