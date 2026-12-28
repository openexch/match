/* Generated SBE (Simple Binary Encoding) message codec. */
package com.match.infrastructure.generated;

import org.agrona.DirectBuffer;


/**
 * Build the memory of a market that a later AddMarket will append
 */
@SuppressWarnings("all")
public final class PrepareMarketDecoder
{
    public static final int BLOCK_LENGTH = 56;
    public static final int TEMPLATE_ID = 13;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 15;
    public static final String SEMANTIC_VERSION = "5.5";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final PrepareMarketDecoder parentMessage = this;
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

    public PrepareMarketDecoder wrap(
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

    public PrepareMarketDecoder wrapAndApplyHeader(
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

    public PrepareMarketDecoder sbeRewind()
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

    public static int genesisIdId()
    {
        return 1;
    }

    public static int genesisIdSinceVersion()
    {
        return 0;
    }

    public static int genesisIdEncodingOffset()
    {
        return 0;
    }

    public static int genesisIdEncodingLength()
    {
        return 8;
    }

    public static String genesisIdMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long genesisIdNullValue()
    {
        return -9223372036854775808L;
    }

    public static long genesisIdMinValue()
    {
        return -9223372036854775807L;
    }

    public static long genesisIdMaxValue()
    {
        return 9223372036854775807L;
    }

    public long genesisId()
    {
        return buffer.getLong(offset + 0, BYTE_ORDER);
    }


    public static int expectedConfigVersionId()
    {
        return 2;
    }

    public static int expectedConfigVersionSinceVersion()
    {
        return 0;
    }

    public static int expectedConfigVersionEncodingOffset()
    {
        return 8;
    }

    public static int expectedConfigVersionEncodingLength()
    {
        return 4;
    }

    public static String expectedConfigVersionMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long expectedConfigVersionNullValue()
    {
        return 4294967295L;
    }

    public static long expectedConfigVersionMinValue()
    {
        return 0L;
    }

    public static long expectedConfigVersionMaxValue()
    {
        return 4294967294L;
    }

    public long expectedConfigVersion()
    {
        return (buffer.getInt(offset + 8, BYTE_ORDER) & 0xFFFF_FFFFL);
    }


    public static int marketIdId()
    {
        return 3;
    }

    public static int marketIdSinceVersion()
    {
        return 0;
    }

    public static int marketIdEncodingOffset()
    {
        return 12;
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
        return buffer.getInt(offset + 12, BYTE_ORDER);
    }


    public static int symbolId()
    {
        return 4;
    }

    public static int symbolSinceVersion()
    {
        return 0;
    }

    public static int symbolEncodingOffset()
    {
        return 16;
    }

    public static int symbolEncodingLength()
    {
        return 16;
    }

    public static String symbolMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static byte symbolNullValue()
    {
        return (byte)0;
    }

    public static byte symbolMinValue()
    {
        return (byte)32;
    }

    public static byte symbolMaxValue()
    {
        return (byte)126;
    }

    public static int symbolLength()
    {
        return 16;
    }


    public byte symbol(final int index)
    {
        if (index < 0 || index >= 16)
        {
            throw new IndexOutOfBoundsException("index out of range: index=" + index);
        }

        final int pos = offset + 16 + (index * 1);

        return buffer.getByte(pos);
    }


    public static String symbolCharacterEncoding()
    {
        return java.nio.charset.StandardCharsets.US_ASCII.name();
    }

    public int getSymbol(final byte[] dst, final int dstOffset)
    {
        final int length = 16;
        if (dstOffset < 0 || dstOffset > (dst.length - length))
        {
            throw new IndexOutOfBoundsException("Copy will go out of range: offset=" + dstOffset);
        }

        buffer.getBytes(offset + 16, dst, dstOffset, length);

        return length;
    }

    public String symbol()
    {
        final byte[] dst = new byte[16];
        buffer.getBytes(offset + 16, dst, 0, 16);

        int end = 0;
        for (; end < 16 && dst[end] != 0; ++end);

        return new String(dst, 0, end, java.nio.charset.StandardCharsets.US_ASCII);
    }


    public int getSymbol(final Appendable value)
    {
        for (int i = 0; i < 16; ++i)
        {
            final int c = buffer.getByte(offset + 16 + i) & 0xFF;
            if (c == 0)
            {
                return i;
            }

            try
            {
                value.append(c > 127 ? '?' : (char)c);
            }
            catch (final java.io.IOException ex)
            {
                throw new java.io.UncheckedIOException(ex);
            }
        }

        return 16;
    }


    public static int minPriceId()
    {
        return 5;
    }

    public static int minPriceSinceVersion()
    {
        return 0;
    }

    public static int minPriceEncodingOffset()
    {
        return 32;
    }

    public static int minPriceEncodingLength()
    {
        return 8;
    }

    public static String minPriceMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long minPriceNullValue()
    {
        return -9223372036854775808L;
    }

    public static long minPriceMinValue()
    {
        return -9223372036854775807L;
    }

    public static long minPriceMaxValue()
    {
        return 9223372036854775807L;
    }

    public long minPrice()
    {
        return buffer.getLong(offset + 32, BYTE_ORDER);
    }


    public static int maxPriceId()
    {
        return 6;
    }

    public static int maxPriceSinceVersion()
    {
        return 0;
    }

    public static int maxPriceEncodingOffset()
    {
        return 40;
    }

    public static int maxPriceEncodingLength()
    {
        return 8;
    }

    public static String maxPriceMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long maxPriceNullValue()
    {
        return -9223372036854775808L;
    }

    public static long maxPriceMinValue()
    {
        return -9223372036854775807L;
    }

    public static long maxPriceMaxValue()
    {
        return 9223372036854775807L;
    }

    public long maxPrice()
    {
        return buffer.getLong(offset + 40, BYTE_ORDER);
    }


    public static int tickSizeId()
    {
        return 7;
    }

    public static int tickSizeSinceVersion()
    {
        return 0;
    }

    public static int tickSizeEncodingOffset()
    {
        return 48;
    }

    public static int tickSizeEncodingLength()
    {
        return 8;
    }

    public static String tickSizeMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long tickSizeNullValue()
    {
        return -9223372036854775808L;
    }

    public static long tickSizeMinValue()
    {
        return -9223372036854775807L;
    }

    public static long tickSizeMaxValue()
    {
        return 9223372036854775807L;
    }

    public long tickSize()
    {
        return buffer.getLong(offset + 48, BYTE_ORDER);
    }


    public String toString()
    {
        if (null == buffer)
        {
            return "";
        }

        final PrepareMarketDecoder decoder = new PrepareMarketDecoder();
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
        builder.append("[PrepareMarket](sbeTemplateId=");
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
        builder.append("genesisId=");
        builder.append(this.genesisId());
        builder.append('|');
        builder.append("expectedConfigVersion=");
        builder.append(this.expectedConfigVersion());
        builder.append('|');
        builder.append("marketId=");
        builder.append(this.marketId());
        builder.append('|');
        builder.append("symbol=");
        for (int i = 0; i < symbolLength() && this.symbol(i) > 0; i++)
        {
            builder.append((char)this.symbol(i));
        }
        builder.append('|');
        builder.append("minPrice=");
        builder.append(this.minPrice());
        builder.append('|');
        builder.append("maxPrice=");
        builder.append(this.maxPrice());
        builder.append('|');
        builder.append("tickSize=");
        builder.append(this.tickSize());

        limit(originalLimit);

        return builder;
    }
    
    public PrepareMarketDecoder sbeSkip()
    {
        sbeRewind();

        return this;
    }
}
