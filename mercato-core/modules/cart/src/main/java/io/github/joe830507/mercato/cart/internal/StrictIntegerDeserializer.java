package io.github.joe830507.mercato.cart.internal;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/**
 * Accepts only JSON integers within {@code int} range, instead of Jackson's default coercion of
 * floats and numeric strings. JSON {@code null} still maps to {@code null} for the caller to reject.
 */
class StrictIntegerDeserializer extends ValueDeserializer<Integer> {

    @Override
    public Integer deserialize(JsonParser parser, DeserializationContext context) {
        if (parser.currentToken() != JsonToken.VALUE_NUMBER_INT
                || parser.getNumberType() != JsonParser.NumberType.INT) {
            return context.reportInputMismatch(this, "value must be a JSON integer within int range");
        }
        return parser.getIntValue();
    }
}
