/* Generated SBE (Simple Binary Encoding) message codec. */
package com.match.infrastructure.generated;

import org.agrona.DirectBuffer;

@SuppressWarnings("all")
public final class JournalHeadDecoder
{
    public static final int BLOCK_LENGTH = 24;
    public static final int TEMPLATE_ID = 29;
    public static final int SCHEMA_ID = 1;
    public static final int SCHEMA_VERSION = 14;
    public static final String SEMANTIC_VERSION = "5.5";
    public static final java.nio.ByteOrder BYTE_ORDER = java.nio.ByteOrder.LITTLE_ENDIAN;

    private final JournalHeadDecoder parentMessage = this;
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

    public JournalHeadDecoder wrap(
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

    public JournalHeadDecoder wrapAndApplyHeader(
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

    public JournalHeadDecoder sbeRewind()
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

    public long checkTerm()
    {
        return buffer.getLong(offset + 0, BYTE_ORDER);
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

    public long checkTimeUs()
    {
        return buffer.getLong(offset + 8, BYTE_ORDER);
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

    public long journalHead()
    {
        return buffer.getLong(offset + 16, BYTE_ORDER);
    }


    public String toString()
    {
        if (null == buffer)
        {
            return "";
        }

        final JournalHeadDecoder decoder = new JournalHeadDecoder();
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
        builder.append("[JournalHead](sbeTemplateId=");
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
        builder.append("checkTerm=");
        builder.append(this.checkTerm());
        builder.append('|');
        builder.append("checkTimeUs=");
        builder.append(this.checkTimeUs());
        builder.append('|');
        builder.append("journalHead=");
        builder.append(this.journalHead());

        limit(originalLimit);

        return builder;
    }
    
    public JournalHeadDecoder sbeSkip()
    {
        sbeRewind();

        return this;
    }
}
