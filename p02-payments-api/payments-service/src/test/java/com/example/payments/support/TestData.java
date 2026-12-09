package com.example.payments.support;

import com.example.ledger.model.Money;
import com.example.payments.domain.PaymentInstruction;
import com.example.payments.domain.PaymentInstruction.Party;
import com.example.payments.validation.Bic;
import com.example.payments.validation.Iban;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Synthetic test data. The IBANs use made-up bank codes (99999 in France, 99999999 in Germany) with
 * correct check digits; the BICs use made-up institution codes. None belongs to a real bank or person.
 */
public final class TestData {

    public static final String DEBTOR_IBAN = "FR7699999000010000000000115";
    public static final String DEBTOR_IBAN_PRINTED = "FR76 9999 9000 0100 0000 0000 115";
    public static final String DEBTOR_BIC = "LEDGFRPPXXX";
    public static final String CREDITOR_IBAN = "DE59999999990000001001";
    public static final String CREDITOR_BIC = "TESTDEFFXXX";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TestData() {
    }

    /** The same payment as {@link #validRequest()}, already parsed: what the service receives. */
    public static PaymentInstruction instruction(String amount) {
        return new PaymentInstruction(
                new Party("Alice Martin", Iban.parse(DEBTOR_IBAN), new Bic(DEBTOR_BIC)),
                new Party("Bob Schmidt", Iban.parse(CREDITOR_IBAN), new Bic(CREDITOR_BIC)),
                Money.of(amount, "EUR"), "Invoice 2026-0042", null);
    }

    /** A valid POST /payments body as a JSON tree, so a test can change one field before sending it. */
    public static ObjectNode validRequest() {
        ObjectNode root = MAPPER.createObjectNode();
        root.putObject("debtor").put("name", "Alice Martin").put("iban", DEBTOR_IBAN).put("bic", DEBTOR_BIC);
        root.putObject("creditor").put("name", "Bob Schmidt").put("iban", CREDITOR_IBAN).put("bic", CREDITOR_BIC);
        root.putObject("instructedAmount").put("value", "125.50").put("currency", "EUR");
        root.put("remittanceInformation", "Invoice 2026-0042");
        return root;
    }

    public static String validRequestJson() {
        return validRequest().toString();
    }

    /** Sets a text value at a dotted path such as "instructedAmount.value". */
    public static ObjectNode with(ObjectNode root, String path, String value) {
        String[] parts = path.split("\\.");
        ObjectNode node = root;
        for (int i = 0; i < parts.length - 1; i++) {
            node = (ObjectNode) node.get(parts[i]);
        }
        node.put(parts[parts.length - 1], value);
        return root;
    }

    /** Removes the field at a dotted path. */
    public static ObjectNode without(ObjectNode root, String path) {
        String[] parts = path.split("\\.");
        JsonNode node = root;
        for (int i = 0; i < parts.length - 1; i++) {
            node = node.get(parts[i]);
        }
        ((ObjectNode) node).remove(parts[parts.length - 1]);
        return root;
    }
}
