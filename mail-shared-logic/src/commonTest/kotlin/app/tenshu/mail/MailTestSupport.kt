package app.tenshu.mail

import app.tenshu.mail.data.TenshuMailRepository
import org.tenshu.contact.Person
import org.tenshu.contact.client.contactServiceClientModule
import org.tenshu.contact.proxy.initContactService
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.mail.test.MailTestUser
import org.tenshu.mail.test.environmentFor

/**
 * The real repository over [this] user's own proxy: every read and write goes through the chain
 * and the mail operations, as it does through Control.
 */
fun MailTestUser.repository(): TenshuMailRepository {
    // The mail fixture knows contact rows but not the contact service's relations, which the
    // repository reads names through.
    proxy.schemaRegistry.registerConfig(contactServiceClientModule)
    proxy.executionContext.initContactService { InMemoryFileDatabase() }
    var minted = 0
    return TenshuMailRepository(DefaultTenshuClient(environmentFor(proxy)), newMessageId = { "$name-${++minted}" })
}

/** Name the person behind [of]'s contact row, as the user would in Contacts. */
fun MailTestUser.namePerson(of: MailTestUser, displayName: String) {
    proxy.executionContext.saveData(Person.create(proxy.executionContext.context, "person-${of.fingerprint}", displayName))
}
