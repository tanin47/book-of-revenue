Development guide
===================

Requirements:
* Java/JDK 25 
* Docker
* [SBT](https://www.scala-sbt.org/) >= 1.11

[SDKMAN](https://sdkman.io/) is recommended for managing JDK and SBT

Run locally
-------------

1. Run `./setup/start_postgres.sh` to start Postgres in Docker. It creates the databases on the first start:
  * `postgres://bor_dev_user:dev@localhost:5432/bor_dev` for development
  * `postgres://bor_dev_user:dev@localhost:5432/bor_test` for test
  * It runs in the foreground. Press Ctrl+C to stop it. The data is kept.
  * To delete the data, run `docker compose -f setup/compose.dev.yaml down -v`
2. Run `npm install`
3. Run `npm run hmr` to start the frontend hot-reload compilation server
4. Run `sbt run` to run the web server
  * With an empty database, run `CI=true sbt run` instead, so that `app/jooq` isn't regenerated before the tables exist
5. Visit `http://localhost:9000`

To run in the SaaS mode, where anyone can sign up and each customer gets their own database, run `APP_MODE=saas sbt run`.

When running locally, the background jobs are not running. 
If you want to run a background job, you will have to run it manually e.g. `sbt 'runMain background.StripeImporter'`. In the SaaS mode, add `APP_MODE=saas` in front.

Publish & test
-----------------

For initial installation:

1. Run `sbt stage docker:publish`
2. Copy `compose.yaml` to the server
3. Switch to the server
4. Set up `.env` with the required environment variables defined in `compose.yaml` e.g. `APP_DOMAIN`
5. Run `sudo docker compose up -d --pull always`
6. Visit `http://APP_DOMAIN` (not https) to set up

For redeploying:

1. Run `sbt stage docker:publish`
2. Switch to the server
3. Run `sudo docker compose up -d --pull always`
