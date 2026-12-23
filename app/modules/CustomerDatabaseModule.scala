package modules

import com.google.inject.AbstractModule
import customer.{CustomerDatabaseMigrator, CustomerDatabaseProvisioner}
import framework.Helpers.await
import framework.PlayConfig
import play.api.db.evolutions.ApplicationEvolutions
import play.api.{Environment, Mode}

import javax.inject.{Inject, Singleton}

@Singleton
class CustomerDatabaseStarter @Inject() (
  applicationEvolutions: ApplicationEvolutions,
  migrator: CustomerDatabaseMigrator,
  provisioner: CustomerDatabaseProvisioner,
  config: PlayConfig,
  environment: Environment
) {
  if (config.IS_SAAS && environment.mode != Mode.Test && applicationEvolutions.upToDate) {
    await(provisioner.discardAbandoned())
    migrator.migrateAll()
  }
}

class CustomerDatabaseModule extends AbstractModule {
  override def configure(): Unit = {
    bind(classOf[CustomerDatabaseStarter]).asEagerSingleton()
  }
}
