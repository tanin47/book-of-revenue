package customer

import background.ProcessTransactionWorker
import com.google.inject.Injector
import database.services.*
import services.*
import services.MetronomeDataExportPostgresUserService

import javax.inject.{Inject, Singleton}
import scala.reflect.{ClassTag, classTag}

@Singleton
class CustomerServices @Inject() (
  injector: Injector,
  val accountChangeByEventService: AccountChangeByEventService,
  val accountChangeByMonthService: AccountChangeByMonthService,
  val activeCustomerChartService: ActiveCustomerChartService,
  val arAgingChartService: ArAgingChartService,
  val arAgingService: ArAgingService,
  val balanceSheetService: BalanceSheetService,
  val contractualLiabilityService: ContractualLiabilityService,
  val customerService: CustomerService,
  val debitsAndCreditsService: DebitsAndCreditsService,
  val exportedFileService: ExportedFileService,
  val incomeStatementService: IncomeStatementService,
  val invoiceLineItemService: InvoiceLineItemService,
  val journalEntryService: JournalEntryService,
  val metronomeDataExportPostgresUserService: MetronomeDataExportPostgresUserService,
  val monthlyArpaChartService: MonthlyArpaChartService,
  val monthlyGrrService: MonthlyGrrService,
  val monthlyNrrService: MonthlyNrrService,
  val netRevenueService: NetRevenueService,
  val processTransactionWorker: ProcessTransactionWorker,
  val rawStripeObjectService: RawStripeObjectService,
  val revenueWaterfallService: RevenueWaterfallService,
  val stripeAccountService: StripeAccountService,
  val trackedExceptionService: TrackedExceptionService,
  val transactionService: TransactionService,
) {
  def get[T](clazz: Class[T]): T = injector.getInstance(clazz)
  def get[T: ClassTag]: T = get(classTag[T].runtimeClass.asInstanceOf[Class[T]])
}
