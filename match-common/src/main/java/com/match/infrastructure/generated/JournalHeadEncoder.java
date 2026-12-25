/* Generated SBE (Simple Binary Encoding) message codec. */
package com.match.infrastructure.generated;

import org.agrona.MutableDirectBuffer;

@SuppressWarnings("all")
public final class JournalHeadEncoder
{
    public static final int BLOCK_LENGTH = 24;
    public static final int TEMPLATE_ID = 29;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 14;
    public static final String SEMANTIC_VERSION = "5.5";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final JournalHeadEncoder parentMessage = this;
    private MutableDirectBuffer buffer;
    private int offset;
    private int limit;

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

    public MutableDirectBuffer buffer()
    {
        return buffer;
    }

    public int offset()
    {
        return offset;
    }

    public JournalHeadEncoder wrap(final MutableDirectBuffer buffer, final int offset)
    {
        if (buffer != this.buffer)
        {
            this.buffer = buffer;
        }
        this.offset = offset;
        limit(offset + BLOCK_LENGTH);

        return this;
    }

    public JournalHeadEncoder wrapAndApplyHeader(
        final MutableDirectBuffer buffer, final int offset, final MessageHeaderEncoder headerEncoder)
    {
        headerEncoder
            .wrap(buffer, offset)
            .blockLength(BLOCK_LENGTH)
            .templateId(TEMPLATE_ID)
            .schemaId(SCHEMA_ID)
            .version(SCHEMA_VERSION);

        return wrap(buffer, offset + MessageHeaderEncoder.ENCODED_LENGTH);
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

    public static int checkTermId()
    {
        return 1;
    }

    public static int checkTermSinceVersion()
    {
        return 0;
    }

    public static int checkTermEncodingOffset()
    {
        return 0;
    }

    public static int checkTermEncodingLength()
    {
        return 8;
    }

    public static String checkTermMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long checkTermNullValue()
    {
        return -9223372036854775808L;
    }

    public static long checkTermMinValue()
    {
        return -9223372036854775807L;
    }

    public static long checkTermMaxValue()
    {
        return 9223372036854775807L;
    }

    public JournalHeadEncoder checkTerm(final long value)
    {
        buffer.putLong(offset + 0, value, BYTE_ORDER);
        return this;
    }


    public static int checkTimeUsId()
    {
        return 2;
    }

    public static int checkTimeUsSinceVersion()
    {
        return 0;
    }

    public static int checkTimeUsEncodingOffset()
    {
        return 8;
    }

    public static int checkTimeUsEncodingLength()
    {
        return 8;
    }

    public static String checkTimeUsMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long checkTimeUsNullValue()
    {
        return -9223372036854775808L;
    }

    public static long checkTimeUsMinValue()
    {
        return -9223372036854775807L;
    }

    public static long checkTimeUsMaxValue()
    {
        return 9223372036854775807L;
    }

    public JournalHeadEncoder checkTimeUs(final long value)
    {
        buffer.putLong(offset + 8, value, BYTE_ORDER);
        return this;
    }


    public static int journalHeadId()
    {
        return 3;
    }

    public static int journalHeadSinceVersion()
    {
        return 0;
    }

    public static int journalHeadEncodingOffset()
    {
        return 16;
    }

    public static int journalHeadEncodingLength()
    {
        return 8;
    }

    public static String journalHeadMetaAttribute(final MetaAttribute metaAttribute)
    {
        if (MetaAttribute.PRESENCE == metaAttribute)
        {
            return "required";
        }

        return "";
    }

    public static long journalHeadNullValue()
    {
        return -9223372036854775808L;
    }

    public static long journalHeadMinValue()
    {
        return -9223372036854775807L;
    }

    public static long journalHeadMaxValue()
    {
        return 9223372036854775807L;
    }

    public JournalHeadEncoder journalHead(final long value)
    {
        buffer.putLong(offset + 16, value, BYTE_ORDER);
        return this;
    }


    public String toString()
    {
        if (null == buffer)
        {
            return "";
        }

        return appendTo(new StringBuilder()).toString();
    }

    public StringBuilder appendTo(final StringBuilder builder)
    {
        if (null == buffer)
        {
            return builder;
        }

        final JournalHeadDecoder decoder = new JournalHeadDecoder();
        decoder.wrap(buffer, offset, BLOCK_LENGTH, SCHEMA_VERSION);

        return decoder.appendTo(builder);
    }
}
