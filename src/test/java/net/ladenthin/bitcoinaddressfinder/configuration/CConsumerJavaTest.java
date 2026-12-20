// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.configuration;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

import org.junit.jupiter.api.Test;

public class CConsumerJavaTest {

    // <editor-fold defaultstate="collapsed" desc="enableP2shP2wpkh">
    @Test
    public void enableP2shP2wpkh_default_isFalse() {
        // act
        CConsumerJava cConsumerJava = new CConsumerJava();

        // assert
        assertThat(cConsumerJava.enableP2shP2wpkh, is(false));
    }
    // </editor-fold>
}
