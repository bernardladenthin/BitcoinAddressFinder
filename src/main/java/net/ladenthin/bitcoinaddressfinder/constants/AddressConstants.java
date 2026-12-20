// SPDX-FileCopyrightText: 2017-2026 Bernard Ladenthin <bernard.ladenthin@gmail.com>
//
// SPDX-License-Identifier: Apache-2.0
package net.ladenthin.bitcoinaddressfinder.constants;

/**
 * Address-format constants shared across layers. Lives in the
 * {@link net.ladenthin.bitcoinaddressfinder.constants} leaf so that both the
 * {@code io} layer (address-file parsing in
 * {@code net.ladenthin.bitcoinaddressfinder.io.AddressTxtLine}) and the
 * {@code util} layer (CashAddr handling in
 * {@code net.ladenthin.bitcoinaddressfinder.util.Bech32Helper}) can reference a
 * single source of truth without taking a cross-layer dependency on each other.
 *
 * <p>Previously {@code BITCOIN_CASH_PREFIX} lived in {@code io.AddressTxtLine} and was
 * statically imported by {@code util.Bech32Helper}, creating a foundation&rarr;io upward
 * edge (a latent {@code util}&harr;{@code io} cycle hidden from ArchUnit only by
 * compile-time constant inlining). Hosting it here keeps both consumers pointing strictly
 * downward at the {@code constants} leaf.
 */
public final class AddressConstants {

    private AddressConstants() {
        // utility constant holder; not instantiable.
    }

    /** CashAddr URI scheme prefix ({@code "bitcoincash:"}) stripped from Bitcoin Cash addresses. */
    public static final String BITCOIN_CASH_PREFIX = "bitcoincash:";

    /** Number of version (prefix) bytes in a regular Base58Check address. */
    public static final int VERSION_BYTES_REGULAR = 1;

    /** Number of version (prefix) bytes in a ZCash transparent Base58Check address. */
    public static final int VERSION_BYTES_ZCASH = 2;

    /** Number of trailing checksum bytes in a Base58Check address. */
    public static final int CHECKSUM_BYTES_REGULAR = 4;

    /**
     * SegWit witness version 0 (Bech32) — used by P2WPKH / P2WSH. Defined in
     * <a href="https://github.com/bitcoin/bips/blob/master/bip-0173.mediawiki">BIP-173</a>.
     */
    public static final int WITNESS_VERSION_0 = 0;

    /**
     * SegWit witness version 1 (Bech32m) — used by P2TR (Taproot). Defined in
     * <a href="https://github.com/bitcoin/bips/blob/master/bip-0341.mediawiki">BIP-341</a> /
     * <a href="https://github.com/bitcoin/bips/blob/master/bip-0350.mediawiki">BIP-350</a>.
     */
    public static final int WITNESS_VERSION_1 = 1;

    /** Script opcode {@code OP_0}: pushes an empty vector; in a witness program it is witness version 0. */
    public static final int OP_0 = 0x00;

    /** Script opcode that pushes the next 20 bytes ({@code OP_PUSHBYTES_20}), the length of a hash160. */
    public static final int OP_PUSHBYTES_20 = 0x14;

    /**
     * Length of the redeem script of a nested SegWit (P2SH-P2WPKH) output: {@code OP_0 OP_PUSHBYTES_20
     * <hash160 of the compressed public key>}, defined in
     * <a href="https://github.com/bitcoin/bips/blob/master/bip-0141.mediawiki#p2wpkh-nested-in-bip16-p2sh">BIP-141</a>.
     */
    public static final int P2WPKH_REDEEM_SCRIPT_NUM_BYTES = 2 + 20;
}
