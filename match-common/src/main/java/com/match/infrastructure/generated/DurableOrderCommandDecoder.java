/* Generated SBE (Simple Binary Encoding) message codec. */
package com.match.infrastructure.generated;

import org.agrona.DirectBuffer;

@SuppressWarnings("all")
public final class DurableOrderCommandDecoder
{
    public static final int BLOCK_LENGTH = 88;
    public static final int TEMPLATE_ID = 9;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 14;
    public static final String SEMANTIC_VERSION = "5.5";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final DurableOrderCommandDecoder parentMessage = this;
    private DirectBuffer buffer;
    private int offset;
    private int limit;
    int actingBlockLength;
    int actingVersion;

    public int sbeBlockLength()
    {
        return BLOCK_LENGTH;
    }

    public int sbeTemplateId()
    {
        return TEMPLATE_ID;
    }

    public int sbeSchemaId()
    {
        return SCHEMA_ID;
    }

    public int sbeSchemaVersion()
    {
        return SCHEMA_VERSION;
    }

    public String sbeSemanticType()
    {
        return "";
    }

    public DirectBuffer buffer()
    {
        return buffer;
    }

    public int offset()
    {
        return offset;
    }

    public DurableOrderCommandDecoder wrap(
        final DirectBuffer buffer,
        final int offset,
        final int actingBlockLength,
        final int actingVersion)
    {
        if (buffer != this.buffer)
        {
            this.buffer = buffer;
        }
        this.offset = offset;
        this.actingBlockLength = actingBlockLength;
        this.actingVersion = actingVersion;
        limit(offset + actingBlockLength);

        return this;
    }

    public DurableOrderCommandDecoder wrapAndApplyHeader(
        final DirectBuffer buffer,
        final int offset,
        final MessageHeaderDecoder headerDecoder)
    {
        headerDecoder.wrap(buffer, offset);

        final int templateId = headerDecoder.templateId();
        if (TEMPLATE_ID != templateId)
        {
            throw new IllegalStateException("Invalid TEMPLATE_ID: " + templateId);
        }

        return wrap(
            buffer,
            offset + MessageHeaderDecoder.ENCODED_LENGTH,
            headerDecoder.blockLength(),
            headerDecoder.version());
    }

    public DurableOrderCommandDecoder sbeRewind()
    {
        return wrap(buffer, offset, actingBlockLength, actingVersion);
    }

    public int sbeDecodedLength()
    {
        final int currentLimit = limit();
        sbeSkip();
        final int decodedLength = encodedLength();
        limit(currentLimit);

        return decodedLength;
    }

    public int actingVersion()
    {
        return actingVersion;
    }

    public int encodedLength()
    {
        return limit - offset;
    }

    public int limit()
    {
        return limit;
    }

    public void limit(final int limit)
    {
        this.limit = limit;
    }

    public static int commandIdHighId()
    {
        return 1;
    }

    public static int commandIdHighSinceVersion()
    {
        return 0;
    }

    public static int commandIdHighEncodingOffset()
    {
        return 0;
    }

    public static int commandIdHighEncodingLength()
    {
        return 8;
    }

    public static String commandIdHighMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long commandIdHighNullValue()
    {
        return -9223372036854775808L;
    }

    public static long commandIdHighMinValue()
    {
        return -9223372036854775807L;
    }

    public static long commandIdHighMaxValue()
    {
        return 9223372036854775807L;
    }

    public long commandIdHigh()
    {
        return buffer.getLong(offset + 0, BYTE_ORDER);
    }


    public static int commandIdLowId()
    {
        return 2;
    }

    public static int commandIdLowSinceVersion()
    {
        return 0;
    }

    public static int commandIdLowEncodingOffset()
    {
        return 8;
    }

    public static int commandIdLowEncodingLength()
    {
        return 8;
    }

    public static String commandIdLowMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long commandIdLowNullValue()
    {
        return -9223372036854775808L;
    }

    public static long commandIdLowMinValue()
    {
        return -9223372036854775807L;
    }

    public static long commandIdLowMaxValue()
    {
        return 9223372036854775807L;
    }

    public long commandIdLow()
    {
        return buffer.getLong(offset + 8, BYTE_ORDER);
    }


    public static int userIdId()
    {
        return 3;
    }

    public static int userIdSinceVersion()
    {
        return 0;
    }

    public static int userIdEncodingOffset()
    {
        return 16;
    }

    public static int userIdEncodingLength()
    {
        return 8;
    }

    public static String userIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long userIdNullValue()
    {
        return -9223372036854775808L;
    }

    public static long userIdMinValue()
    {
        return -9223372036854775807L;
    }

    public static long userIdMaxValue()
    {
        return 9223372036854775807L;
    }

    public long userId()
    {
        return buffer.getLong(offset + 16, BYTE_ORDER);
    }


    public static int omsOrderIdId()
    {
        return 4;
    }

    public static int omsOrderIdSinceVersion()
    {
        return 0;
    }

    public static int omsOrderIdEncodingOffset()
    {
        return 24;
    }

    public static int omsOrderIdEncodingLength()
    {
        return 8;
    }

    public static String omsOrderIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long omsOrderIdNullValue()
    {
        return -9223372036854775808L;
    }

    public static long omsOrderIdMinValue()
    {
        return -9223372036854775807L;
    }

    public static long omsOrderIdMaxValue()
    {
        return 9223372036854775807L;
    }

    public long omsOrderId()
    {
        return buffer.getLong(offset + 24, BYTE_ORDER);
    }


    public static int oldOrderIdId()
    {
        return 5;
    }

    public static int oldOrderIdSinceVersion()
    {
        return 0;
    }

    public static int oldOrderIdEncodingOffset()
    {
        return 32;
    }

    public static int oldOrderIdEncodingLength()
    {
        return 8;
    }

    public static String oldOrderIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long oldOrderIdNullValue()
    {
        return -9223372036854775808L;
    }

    public static long oldOrderIdMinValue()
    {
        return -9223372036854775807L;
    }

    public static long oldOrderIdMaxValue()
    {
        return 9223372036854775807L;
    }

    public long oldOrderId()
    {
        return buffer.getLong(offset + 32, BYTE_ORDER);
    }


    public static int priceId()
    {
        return 6;
    }

    public static int priceSinceVersion()
    {
        return 0;
    }

    public static int priceEncodingOffset()
    {
        return 40;
    }

    public static int priceEncodingLength()
    {
        return 8;
    }

    public static String priceMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long priceNullValue()
    {
        return -9223372036854775808L;
    }

    public static long priceMinValue()
    {
        return -9223372036854775807L;
    }

    public static long priceMaxValue()
    {
        return 9223372036854775807L;
    }

    public long price()
    {
        return buffer.getLong(offset + 40, BYTE_ORDER);
    }


    public static int quantityId()
    {
        return 7;
    }

    public static int quantitySinceVersion()
    {
        return 0;
    }

    public static int quantityEncodingOffset()
    {
        return 48;
    }

    public static int quantityEncodingLength()
    {
        return 8;
    }

    public static String quantityMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long quantityNullValue()
    {
        return -9223372036854775808L;
    }

    public static long quantityMinValue()
    {
        return -9223372036854775807L;
    }

    public static long quantityMaxValue()
    {
        return 9223372036854775807L;
    }

    public long quantity()
    {
        return buffer.getLong(offset + 48, BYTE_ORDER);
    }


    public static int budgetId()
    {
        return 8;
    }

    public static int budgetSinceVersion()
    {
        return 0;
    }

    public static int budgetEncodingOffset()
    {
        return 56;
    }

    public static int budgetEncodingLength()
    {
        return 8;
    }

    public static String budgetMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long budgetNullValue()
    {
        return -9223372036854775808L;
    }

    public static long budgetMinValue()
    {
        return -9223372036854775807L;
    }

    public static long budgetMaxValue()
    {
        return 9223372036854775807L;
    }

    public long budget()
    {
        return buffer.getLong(offset + 56, BYTE_ORDER);
    }


    public static int marketIdId()
    {
        return 9;
    }

    public static int marketIdSinceVersion()
    {
        return 0;
    }

    public static int marketIdEncodingOffset()
    {
        return 64;
    }

    public static int marketIdEncodingLength()
    {
        return 4;
    }

    public static String marketIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static int marketIdNullValue()
    {
        return -2147483648;
    }

    public static int marketIdMinValue()
    {
        return -2147483647;
    }

    public static int marketIdMaxValue()
    {
        return 2147483647;
    }

    public int marketId()
    {
        return buffer.getInt(offset + 64, BYTE_ORDER);
    }


    public static int commandKindId()
    {
        return 10;
    }

    public static int commandKindSinceVersion()
    {
        return 0;
    }

    public static int commandKindEncodingOffset()
    {
        return 68;
    }

    public static int commandKindEncodingLength()
    {
        return 1;
    }

    public static String commandKindMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short commandKindNullValue()
    {
        return (short)255;
    }

    public static short commandKindMinValue()
    {
        return (short)0;
    }

    public static short commandKindMaxValue()
    {
        return (short)254;
    }

    public short commandKind()
    {
        return ((short)(buffer.getByte(offset + 68) & 0xFF));
    }


    public static int orderTypeId()
    {
        return 11;
    }

    public static int orderTypeSinceVersion()
    {
        return 0;
    }

    public static int orderTypeEncodingOffset()
    {
        return 69;
    }

    public static int orderTypeEncodingLength()
    {
        return 1;
    }

    public static String orderTypeMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short orderTypeNullValue()
    {
        return (short)255;
    }

    public static short orderTypeMinValue()
    {
        return (short)0;
    }

    public static short orderTypeMaxValue()
    {
        return (short)254;
    }

    public short orderType()
    {
        return ((short)(buffer.getByte(offset + 69) & 0xFF));
    }


    public static int orderSideId()
    {
        return 12;
    }

    public static int orderSideSinceVersion()
    {
        return 0;
    }

    public static int orderSideEncodingOffset()
    {
        return 70;
    }

    public static int orderSideEncodingLength()
    {
        return 1;
    }

    public static String orderSideMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short orderSideNullValue()
    {
        return (short)255;
    }

    public static short orderSideMinValue()
    {
        return (short)0;
    }

    public static short orderSideMaxValue()
    {
        return (short)254;
    }

    public short orderSide()
    {
        return ((short)(buffer.getByte(offset + 70) & 0xFF));
    }


    public static int timeInForceId()
    {
        return 13;
    }

    public static int timeInForceSinceVersion()
    {
        return 12;
    }

    public static int timeInForceEncodingOffset()
    {
        return 71;
    }

    public static int timeInForceEncodingLength()
    {
        return 1;
    }

    public static String timeInForceMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static short timeInForceNullValue()
    {
        return (short)255;
    }

    public static short timeInForceMinValue()
    {
        return (short)0;
    }

    public static short timeInForceMaxValue()
    {
        return (short)254;
    }

    public short timeInForce()
    {
        if (parentMessage.actingVersion < 12)
        {
            return (short)255;
        }

        return ((short)(buffer.getByte(offset + 71) & 0xFF));
    }


    public static int expectedOldRemainingId()
    {
        return 14;
    }

    public static int expectedOldRemainingSinceVersion()
    {
        return 12;
    }

    public static int expectedOldRemainingEncodingOffset()
    {
        return 72;
    }

    public static int expectedOldRemainingEncodingLength()
    {
        return 8;
    }

    public static String expectedOldRemainingMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long expectedOldRemainingNullValue()
    {
        return -9223372036854775808L;
    }

    public static long expectedOldRemainingMinValue()
    {
        return -9223372036854775807L;
    }

    public static long expectedOldRemainingMaxValue()
    {
        return 9223372036854775807L;
    }

    public long expectedOldRemaining()
    {
        if (parentMessage.actingVersion < 12)
        {
            return -9223372036854775808L;
        }

        return buffer.getLong(offset + 72, BYTE_ORDER);
    }


    public static int executeBeforeUsId()
    {
        return 15;
    }

    public static int executeBeforeUsSinceVersion()
    {
        return 14;
    }

    public static int executeBeforeUsEncodingOffset()
    {
        return 80;
    }

    public static int executeBeforeUsEncodingLength()
    {
        return 8;
    }

    public static String executeBeforeUsMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long executeBeforeUsNullValue()
    {
        return -9223372036854775808L;
    }

    public static long executeBeforeUsMinValue()
    {
        return -9223372036854775807L;
    }

    public static long executeBeforeUsMaxValue()
    {
        return 9223372036854775807L;
    }

    public long executeBeforeUs()
    {
        if (parentMessage.actingVersion < 14)
        {
            return -9223372036854775808L;
        }

        return buffer.getLong(offset + 80, BYTE_ORDER);
    }


    public String toString()
    {
        if (null == buffer)
        {
            return "";
        }

        final DurableOrderCommandDecoder decoder = new DurableOrderCommandDecoder();
        decoder.wrap(buffer, offset, actingBlockLength, actingVersion);

        return decoder.appendTo(new StringBuilder()).toString();
    }

    public StringBuilder appendTo(final StringBuilder builder)
    {
        if (null == buffer)
        {
            return builder;
        }

        final int originalLimit = limit();
        limit(offset + actingBlockLength);
        builder.append("[DurableOrderCommand](sbeTemplateId=");
        builder.append(TEMPLATE_ID);
        builder.append("|sbeSchemaId=");
        builder.append(SCHEMA_ID);
        builder.append("|sbeSchemaVersion=");
        if (parentMessage.actingVersion != SCHEMA_VERSION)
        {
            builder.append(parentMessage.actingVersion);
            builder.append('/');
        }
        builder.append(SCHEMA_VERSION);
        builder.append("|sbeBlockLength=");
        if (actingBlockLength != BLOCK_LENGTH)
        {
            builder.append(actingBlockLength);
            builder.append('/');
        }
        builder.append(BLOCK_LENGTH);
        builder.append("):");
        builder.append("commandIdHigh=");
        builder.append(this.commandIdHigh());
        builder.append('|');
        builder.append("commandIdLow=");
        builder.append(this.commandIdLow());
        builder.append('|');
        builder.append("userId=");
        builder.append(this.userId());
        builder.append('|');
        builder.append("omsOrderId=");
        builder.append(this.omsOrderId());
        builder.append('|');
        builder.append("oldOrderId=");
        builder.append(this.oldOrderId());
        builder.append('|');
        builder.append("price=");
        builder.append(this.price());
        builder.append('|');
        builder.append("quantity=");
        builder.append(this.quantity());
        builder.append('|');
        builder.append("budget=");
        builder.append(this.budget());
        builder.append('|');
        builder.append("marketId=");
        builder.append(this.marketId());
        builder.append('|');
        builder.append("commandKind=");
        builder.append(this.commandKind());
        builder.append('|');
        builder.append("orderType=");
        builder.append(this.orderType());
        builder.append('|');
        builder.append("orderSide=");
        builder.append(this.orderSide());
        builder.append('|');
        builder.append("timeInForce=");
        builder.append(this.timeInForce());
        builder.append('|');
        builder.append("expectedOldRemaining=");
        builder.append(this.expectedOldRemaining());
        builder.append('|');
        builder.append("executeBeforeUs=");
        builder.append(this.executeBeforeUs());

        limit(originalLimit);

        return builder;
    }
    
    public DurableOrderCommandDecoder sbeSkip()
    {
        sbeRewind();

        return this;
    }
}
