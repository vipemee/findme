package io.github.vipemee.hopmap.mls

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnAccountTest {
    @Test fun sameLoginIgnoringCase() = assertTrue(GroupRepository.isOwnAccount(" Bob@Murena.io ", "bob@murena.io"))

    @Test fun emailMatchesBareLogin() = assertTrue(GroupRepository.isOwnAccount("bob@murena.io", "bob"))

    @Test fun otherPersonIsNotOwn() = assertFalse(GroupRepository.isOwnAccount("bobby@murena.io", "bob"))

    @Test fun differentDomainWithEmailLoginIsNotOwn() = assertFalse(GroupRepository.isOwnAccount("bob@other.org", "bob@murena.io"))

    @Test fun emptyIsNotOwn() = assertFalse(GroupRepository.isOwnAccount("", "bob"))
}
