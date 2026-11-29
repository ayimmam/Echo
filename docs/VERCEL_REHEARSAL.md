# Deploy the Echo rehearsal to Vercel

This project is for synthetic testing of the Django pilot service. Use generated lessons, synthetic school rosters and test credentials. Classroom deployment and live research data remain subject to the Ethiopian hosting and retention review.

[![Deploy a copy with Vercel](https://vercel.com/button)](https://vercel.com/new/clone?repository-url=https%3A%2F%2Fgithub.com%2Fayimmam%2FEcho%2Ftree%2Fecho-vercel-rehearsal&root-directory=server%2Fpilot&project-name=echo-pilot-rehearsal&env=ECHO_VERCEL_DATABASE_URL%2CECHO_SECRET_KEY%2CCRON_SECRET%2CECHO_VERCEL_OPERATOR_PASSWORD)

The button opens Vercel’s **clone** flow. To keep the existing GitHub repository connected, select **Add New → Project → Import** in Vercel and choose `ayimmam/Echo`. Set **Root Directory** to `server/pilot` and deploy the `echo-vercel-rehearsal` branch. Use that branch as the Vercel project’s production branch so its stable URL and cron job serve the rehearsal. Vercel’s *Production* label refers to the deployment target within that test project. Leave the framework and build command on automatic, and leave Vercel system environment variables enabled. [Import a monorepo project](https://vercel.com/docs/monorepos#add-a-monorepo-through-the-vercel-dashboard) · [Django builds on Vercel](https://vercel.com/docs/frameworks/full-stack/django)

## First import

Create or select an isolated PostgreSQL database for this test project. Use the provider’s **direct** connection URL with a hostname and TLS. The build migrates the database and takes a session lock, so use a direct endpoint even if the provider also offers transaction pooling. Set the four environment variables in the import form. Set them only for the environment and branch using this database.

| Variable | Value |
|---|---|
| `ECHO_VERCEL_DATABASE_URL` | Dedicated, direct PostgreSQL DSN with database name, user and password |
| `ECHO_SECRET_KEY` | Unique random secret of at least 50 characters. Generate with `openssl rand -hex 32` |
| `CRON_SECRET` | A different random secret of at least 32 characters. Generate with `openssl rand -hex 32` again |
| `ECHO_VERCEL_OPERATOR_PASSWORD` | A strong, private password for the initial `echo-rehearsal` account |

Select **Deploy**. The build automatically applies migrations, initializes retention, and creates a restricted operator account on first deploy. Later builds preserve its password. The normal Vercel Django handler collects and serves static files. Vercel runs the authenticated purge route daily at 02:15 UTC for this rehearsal, and `/readyz` allows up to 48 hours since the last success. Use separate database credentials for any other preview environments. [Vercel Django static assets](https://vercel.com/docs/frameworks/full-stack/django#serving-static-assets) · [Vercel cron](https://vercel.com/docs/cron-jobs)

## Test the deployed project

1. Open the stable URL. The home page redirects to Django sign-in. Use the `echo-rehearsal` account to open **Practice library** and **Pilot operations**. Check `/healthz`, `/readyz`, and `/static/research/practices.css` over HTTPS.
2. From a local shell with the staged database settings loaded privately, use `python manage.py submit_december_drafts echo-rehearsal` from `server/pilot`. Set `ECHO_ENV=vercel-staging` and `ECHO_ALLOWED_HOSTS` to the Vercel hostname when running management commands outside Vercel. Use the same Python 3.12 dependencies from `uv sync --locked`. Use distinct test accounts for educator and Amharic reviews and for different school roles.
3. To test actual pack publication, generate a disposable P-256 PEM with `openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out rehearsal.pem`. Base64-encode the PEM as one line, save it privately in `ECHO_VERCEL_SIGNING_KEY`, and redeploy. Export the matching DER public key for a rehearsal Android build. Use a different key for the field release.
4. Create synthetic school fixtures and issue synthetic codes with `python manage.py issue_enrollment --schema-version 3`. Test replay, correction, withdrawal and school isolation. For Android connectivity, use a separately labeled test APK bound to the stable rehearsal HTTPS origin. If Vercel deployment protection requires a browser login, the Android client cannot pass that interstitial. Use a test URL reachable by the app through your approved project setup.
5. Rehearse analytics export manually with synthetic data. PostHog export stays opt-in through the existing management command. Keep the test project and database out of the live data path when moving to Zergaw.

For `/readyz` returning 503, check migration and purge output and verify the scheduled job and token. For a failed build following another active build, wait for it to finish and redeploy. For a certificate error from PostgreSQL, use the direct provider hostname and credentials. The rehearsal verifies database certificates and hostnames with the bundled Certifi CA store.
