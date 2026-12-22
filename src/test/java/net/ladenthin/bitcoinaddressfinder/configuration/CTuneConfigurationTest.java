// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.configuration;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;

import java.util.Collections;
import net.ladenthin.bitcoinaddressfinder.constants.OpenClKernelConstants;
import org.junit.jupiter.api.Test;

public class CTuneConfigurationTest {

    // <editor-fold defaultstate="collapsed" desc="batchSizeInBitsCandidates">
    /**
     * The default sweep ends at the framework maximum, not beyond it: a candidate above
     * {@link OpenClKernelConstants#BIT_COUNT_FOR_MAX_CHUNKS_ARRAY} is refused by {@code BitHelper} and would only
     * be a failed arm in every default run. Anchored on the constant, so lowering the maximum (as the nested
     * SegWit slot did, 24 to 23) fails here until the list follows.
     */
    @Test
    public void batchSizeInBitsCandidates_default_endsAtTheFrameworkMaximum() {
        // arrange
        CTuneConfiguration cTuneConfiguration = new CTuneConfiguration();

        // act
        int highestCandidate = Collections.max(cTuneConfiguration.batchSizeInBitsCandidates);

        // assert
        assertThat(highestCandidate, is(equalTo(OpenClKernelConstants.BIT_COUNT_FOR_MAX_CHUNKS_ARRAY)));
    }
    // </editor-fold>
}
