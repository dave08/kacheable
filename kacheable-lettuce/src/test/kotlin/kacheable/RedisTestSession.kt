package kacheable

import de.infix.testBalloon.framework.core.TestSession
import de.infix.testBalloon.framework.core.testScope

/** Real Redis I/O must not race an automatically advancing virtual deadline clock. */
class RedisTestSession : TestSession(testConfig = DefaultConfiguration.testScope(isEnabled = false))
