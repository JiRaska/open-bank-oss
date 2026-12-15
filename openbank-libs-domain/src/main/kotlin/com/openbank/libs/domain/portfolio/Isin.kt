// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.domain.portfolio

/**
 * ISO 6166 ISIN: a two-letter country prefix, nine alphanumeric NSIN characters and a Luhn
 * check digit over the letters-as-numbers expansion (#16773).
 *
 * The prefix is checked against the ISO 3166-1 alpha-2 country codes plus the ISIN-specific
 * prefixes `XS` (international securities, Euroclear/Clearstream), `EU`, `XA`–`XD`, `XF`
 * (EU-area supranational/modelled codes) and `QS`, `QT` — the same set the differential
 * oracle uses in `.github/scripts/identifier-differential.py`.
 */
object Isin {
    private val FORMAT = Regex("[A-Z]{2}[A-Z0-9]{9}[0-9]")
    private const val RADIX = 36
    private const val DECIMAL = 10

    fun isValid(isin: String): Boolean {
        if (!FORMAT.matches(isin)) return false
        if (isin.substring(0, 2) !in COUNTRY_PREFIXES) return false
        val digits = isin.dropLast(1).map { it.digitToInt(RADIX) }.joinToString("")
        val sum = digits.reversed().mapIndexed { i, c ->
            val n = c.digitToInt() * if (i % 2 == 0) 2 else 1
            n / DECIMAL + n % DECIMAL
        }.sum()
        return (DECIMAL - sum % DECIMAL) % DECIMAL == isin.last().digitToInt()
    }

    private val COUNTRY_PREFIXES: Set<String> = (
        "AD AE AF AG AI AL AM AO AQ AR AS AT AU AW AX AZ " +
            "BA BB BD BE BF BG BH BI BJ BL BM BN BO BQ BR BS BT BV BW BY BZ " +
            "CA CC CD CF CG CH CI CK CL CM CN CO CR CU CV CW CX CY CZ " +
            "DE DJ DK DM DO DZ " +
            "EC EE EG EH ER ES ET " +
            "FI FJ FK FM FO FR " +
            "GA GB GD GE GF GG GH GI GL GM GN GP GQ GR GS GT GU GW GY " +
            "HK HM HN HR HT HU " +
            "ID IE IL IM IN IO IQ IR IS IT " +
            "JE JM JO JP " +
            "KE KG KH KI KM KN KP KR KW KY KZ " +
            "LA LB LC LI LK LR LS LT LU LV LY " +
            "MA MC MD ME MF MG MH MK ML MM MN MO MP MQ MR MS MT MU MV MW MX MY MZ " +
            "NA NC NE NF NG NI NL NO NP NR NU NZ " +
            "OM " +
            "PA PE PF PG PH PK PL PM PN PR PS PT PW PY " +
            "QA " +
            "RE RO RS RU RW " +
            "SA SB SC SD SE SG SH SI SJ SK SL SM SN SO SR SS ST SV SX SY SZ " +
            "TC TD TF TG TH TJ TK TL TM TN TO TR TT TV TW TZ " +
            "UA UG UM US UY UZ " +
            "VA VC VE VG VI VN VU " +
            "WF WS " +
            "YE YT " +
            "ZA ZM ZW"
        ).split(" ").toSet() + setOf("XS", "EU", "XA", "XB", "XC", "XD", "XF", "QS", "QT")
}
