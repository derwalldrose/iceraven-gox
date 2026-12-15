/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package androidx.test.ext.junit.runners

import org.junit.runners.BlockJUnit4ClassRunner

/** Stand-in for the real runner, so the proxy tests also run on a plain JVM (see run.sh). */
class AndroidJUnit4(klass: Class<*>) : BlockJUnit4ClassRunner(klass)
