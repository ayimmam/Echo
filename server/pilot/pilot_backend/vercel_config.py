"""Configuration for the isolated, synthetic-only Vercel rehearsal."""

from urllib.parse import urlsplit

import certifi
from django.core.exceptions import ImproperlyConfigured
from psycopg import ProgrammingError
from psycopg.conninfo import conninfo_to_dict


def database(url):
    if not url.startswith(("postgresql://", "postgres://")):
        raise ImproperlyConfigured("Set ECHO_VERCEL_DATABASE_URL to the dedicated synthetic PostgreSQL URL.")
    try:
        options = conninfo_to_dict(url)
        hostname = urlsplit(url).hostname
    except (ValueError, ProgrammingError):
        raise ImproperlyConfigured("The synthetic PostgreSQL URL is invalid.") from None
    if not hostname or not all(options.get(key) for key in ("dbname", "user", "password", "host")):
        raise ImproperlyConfigured("The synthetic PostgreSQL URL needs a host, database, user and password.")
    if options["host"] != hostname or options.get("hostaddr"):
        raise ImproperlyConfigured("Use a single verified database hostname in ECHO_VERCEL_DATABASE_URL.")
    return {
        "ENGINE": "django.db.backends.postgresql",
        "NAME": options["dbname"],
        "USER": options["user"],
        "PASSWORD": options["password"],
        "HOST": hostname,
        "PORT": options.get("port", "5432"),
        "CONN_MAX_AGE": 0,
        "OPTIONS": {
            "sslmode": "verify-full",
            # Use the installed CA bundle in both Vercel's build image and the deployed function.
            "sslrootcert": certifi.where(),
            "connect_timeout": 10,
        },
    }
