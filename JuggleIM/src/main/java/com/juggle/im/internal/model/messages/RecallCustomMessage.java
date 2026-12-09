package com.juggle.im.internal.model.messages;

import com.juggle.im.model.MessageContent;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

public class RecallCustomMessage extends MessageContent {
    public static final String CONTENT_TYPE = "jg:recallcustom";

    private long mStartTime = -1;
    private long mEndTime = -1;
    private String mSenderId;

    public RecallCustomMessage() {
        mContentType = CONTENT_TYPE;
    }

    @Override
    public byte[] encode() {
        return new byte[0];
    }

    @Override
    public void decode(byte[] data) {
        if (data == null) return;
        try {
            JSONObject json = new JSONObject(new String(data, StandardCharsets.UTF_8));
            Object begin = json.opt("begin");
            Object end = json.opt("end");
            Object senderId = json.opt("sender_id");
            if ((!json.isNull("begin") && !(begin instanceof Number))
                    || (!json.isNull("end") && !(end instanceof Number))
                    || (!json.isNull("sender_id") && !(senderId instanceof String))) {
                return;
            }
            mStartTime = begin instanceof Number ? ((Number) begin).longValue() : 0;
            mEndTime = end instanceof Number ? ((Number) end).longValue() : 0;
            mSenderId = senderId instanceof String ? (String) senderId : null;
        } catch (JSONException ignored) {
        }
    }

    @Override
    public int getFlags() {
        return MessageFlag.IS_CMD.getValue();
    }

    public long getStartTime() {
        return mStartTime;
    }

    public long getEndTime() {
        return mEndTime;
    }

    public String getSenderId() {
        return mSenderId;
    }
}
