# Author: Animesh Kumar Dubey
"""Healthy means that the database is there. An administrator makes it in a real account."""

import snowflake.connector

with snowflake.connector.connect(
    account="local", user="local", password="local-only", host="127.0.0.1", port=8020, protocol="http"
) as connection:
    connection.cursor().execute("CREATE DATABASE IF NOT EXISTS TREASURY")
