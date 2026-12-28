package app.tenshu.mail.ui

/**
 * Whether this platform's Control can sign in to another provider's IMAP server, so Mail offers
 * *Other mail accounts…* (`mail-private-email-service.md` §3.11): the desktop alone for now. ⚠ Off
 * where it cannot work, rather than asking for a password Control would only refuse.
 */
internal expect val addsMailAccounts: Boolean
