package com.juggle.im.internal;

import android.text.TextUtils;

import com.juggle.im.JErrorCode;
import com.juggle.im.JIMConst;
import com.juggle.im.interfaces.IConversationManager;
import com.juggle.im.internal.core.JIMCore;
import com.juggle.im.internal.core.network.wscallback.AddConversationCallback;
import com.juggle.im.internal.core.network.wscallback.SyncConversationsCallback;
import com.juggle.im.internal.core.network.wscallback.WebSocketDataCallback;
import com.juggle.im.internal.core.network.wscallback.WebSocketTimestampCallback;
import com.juggle.im.internal.model.ConcreteConversationInfo;
import com.juggle.im.internal.model.ConcreteMessage;
import com.juggle.im.internal.model.messages.ClearUnreadMessage;
import com.juggle.im.internal.model.messages.TopConvMessage;
import com.juggle.im.internal.model.messages.UnDisturbConvMessage;
import com.juggle.im.internal.util.IntervalGenerator;
import com.juggle.im.internal.util.JLogger;
import com.juggle.im.model.Conversation;
import com.juggle.im.model.ConversationInfo;
import com.juggle.im.model.ConversationMentionInfo;
import com.juggle.im.model.ConversationTagInfo;
import com.juggle.im.model.FriendInfo;
import com.juggle.im.model.GetConversationOptions;
import com.juggle.im.model.GroupInfo;
import com.juggle.im.model.Message;
import com.juggle.im.model.MessageContent;
import com.juggle.im.model.MessageMentionInfo;
import com.juggle.im.model.UserInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;

public class ConversationManager implements IConversationManager, MessageManager.ISendReceiveListener {

    public ConversationManager(JIMCore core, UserInfoManager userInfoManager, MessageManager messageManager) {
        this.mCore = core;
        this.mUserInfoManager = userInfoManager;
        this.mMessageManager = messageManager;
        this.mCachedSyncTime = -1;
    }

    @Override
    public void createConversationInfo(Conversation conversation, ICreateConversationInfoCallback callback) {
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-Create", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        mCore.getWebSocket().addConversationInfo(conversation, mCore.getUserId(), new AddConversationCallback() {
            @Override
            public void onSuccess(long timestamp, ConcreteConversationInfo conversationInfo) {
                JLogger.i("CONV-Create", "success");
                mMessageManager.updateMessageSendSyncTime(timestamp);
                ConcreteConversationInfo added = doConversationsAdd(conversationInfo);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> callback.onSuccess(added));
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-Create", "fail, code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
                }
            }
        });
    }

    @Override
    public List<ConversationInfo> getConversationInfoList() {
        return mCore.getDbManager().getConversationInfoList();
    }

    @Override
    public List<ConversationInfo> getConversationInfoList(int[] conversationTypes, int count, long timestamp, JIMConst.PullDirection direction) {
        GetConversationOptions options = new GetConversationOptions();
        options.setConversationTypes(conversationTypes);
        options.setCount(count);
        options.setTimestamp(timestamp);
        options.setPullDirection(direction);
        return getConversationInfoList(options);
    }

    @Override
    public List<ConversationInfo> getConversationInfoList(GetConversationOptions options) {
        return mCore.getDbManager().getConversationInfoList(options);
    }

    @Override
    public List<ConversationInfo> getConversationInfoList(int count, long timestamp, JIMConst.PullDirection direction) {
        return getConversationInfoList(null, count, timestamp, direction);
    }

    @Override
    public ConversationInfo getConversationInfo(Conversation conversation) {
        return mCore.getDbManager().getConversationInfo(conversation);
    }

    @Override
    public void deleteConversationInfo(Conversation conversation, ISimpleCallback callback) {
        if (conversation == null || conversation.getConversationId() == null) {
            JLogger.e("CONV-Delete", "fail, invalid parameter");
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(JErrorCode.INVALID_PARAM));
            }
            return;
        }
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-Delete", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        mCore.getWebSocket().deleteConversationInfo(conversation, mCore.getUserId(), new WebSocketTimestampCallback() {
            @Override
            public void onSuccess(long timestamp) {
                JLogger.i("CONV-Delete", "success");
                mMessageManager.updateMessageSendSyncTime(timestamp);
                ConversationInfo conversationInfo = mCore.getDbManager().getConversationInfo(conversation);
                List<Conversation> deleteList = new ArrayList<>();
                deleteList.add(conversation);
                mCore.getDbManager().deleteConversationInfo(deleteList);
                if (callback != null) {
                    mCore.getCallbackHandler().post(callback::onSuccess);
                }
                if (conversationInfo != null && mListenerMap != null) {
                    List<ConversationInfo> list = new ArrayList<>();
                    list.add(conversationInfo);
                    for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                        mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoDelete(list));
                    }
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-Delete", "fail, code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
                }
            }
        });
    }

    @Override
    public void setDraft(Conversation conversation, String draft) {
        mCore.getDbManager().setDraft(conversation, draft);
        ConversationInfo info = mCore.getDbManager().getConversationInfo(conversation);
        if (mListenerMap != null && info != null) {
            List<ConversationInfo> l = new ArrayList<>();
            l.add(info);
            for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(l));
            }
        }
    }

    @Override
    public void clearDraft(Conversation conversation) {
        setDraft(conversation, "");
    }

    @Override
    public void setMute(Conversation conversation, boolean isMute, ISimpleCallback callback) {
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-Mute", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        mCore.getWebSocket().setMute(conversation, isMute, mCore.getUserId(), new WebSocketTimestampCallback() {
            @Override
            public void onSuccess(long timestamp) {
                JLogger.i("CONV-Mute", "success");
                mMessageManager.updateMessageSendSyncTime(timestamp);
                mCore.getDbManager().setMute(conversation, isMute);
                if (callback != null) {
                    mCore.getCallbackHandler().post(callback::onSuccess);
                }
                ConversationInfo conversationInfo = mCore.getDbManager().getConversationInfo(conversation);
                if (conversationInfo != null && mListenerMap != null) {
                    List<ConversationInfo> list = new ArrayList<>();
                    list.add(conversationInfo);
                    for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                        mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(list));
                    }
                }
                noticeTotalUnreadCountChange();
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-Mute", "fail, code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
                }
            }
        });
    }

    @Override
    public void setTop(Conversation conversation, boolean isTop, ISimpleCallback callback) {
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-Top", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        mCore.getWebSocket().setConversationTop(conversation, isTop, mCore.getUserId(), new WebSocketTimestampCallback() {
            @Override
            public void onSuccess(long timestamp) {
                JLogger.i("CONV-Top", "success");
                mMessageManager.updateMessageSendSyncTime(timestamp);
                mCore.getDbManager().setTop(conversation, isTop, timestamp);
                if (callback != null) {
                    mCore.getCallbackHandler().post(callback::onSuccess);
                }
                ConversationInfo conversationInfo = mCore.getDbManager().getConversationInfo(conversation);
                if (conversationInfo != null && mListenerMap != null) {
                    List<ConversationInfo> list = new ArrayList<>();
                    list.add(conversationInfo);
                    for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                        mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(list));
                    }
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-Top", "fail, code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
                }
            }
        });
    }

    @Override
    public List<ConversationInfo> getTopConversationInfoList(int count, long timestamp, JIMConst.PullDirection direction) {
        return mCore.getDbManager().getTopConversationInfoList(null, count, timestamp, direction);
    }

    @Override
    public int getTotalUnreadCount() {
        return mCore.getDbManager().getTotalUnreadCount();
    }

    @Override
    public int getUnreadCountWithTypes(int[] conversationTypes) {
        return mCore.getDbManager().getUnreadCountWithTypes(conversationTypes);
    }

    @Override
    public int getUnreadCountWithTag(String tagId) {
        if (TextUtils.isEmpty(tagId)) {
            return 0;
        }
        return mCore.getDbManager().getUnreadCountWithTag(tagId);
    }

    @Override
    public void clearUnreadCount(Conversation conversation, ISimpleCallback callback) {
        if (conversation == null || conversation.getConversationId() == null) {
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(JErrorCode.INVALID_PARAM));
            }
            return;
        }
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-ClearUnread", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        ConcreteConversationInfo info = mCore.getDbManager().getConversationInfo(conversation);
        if (info == null) {
            int errorCode = JErrorCode.INVALID_PARAM;
            JLogger.e("CONV-ClearUnread", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        String lastMessageId = "";
        if (info.getLastMessage() != null && info.getLastMessage().getMessageId() != null) {
            lastMessageId = info.getLastMessage().getMessageId();
        }
        mCore.getWebSocket().clearUnreadCount(conversation, mCore.getUserId(), info.getLastMessageIndex(), lastMessageId, info.getLastMessage() == null ? 0L : info.getLastMessage().getTimestamp(), new WebSocketTimestampCallback() {
            @Override
            public void onSuccess(long timestamp) {
                JLogger.i("CONV-ClearUnread", "success");
                mMessageManager.updateMessageSendSyncTime(timestamp);
                mCore.getDbManager().clearUnreadCount(conversation, info.getLastMessageIndex());
                if (mCore.getMentionClearType() == 0) {
                    mCore.getDbManager().setMentionInfo(conversation, "");
                }
                mCore.getDbManager().setUnread(conversation, false);
                if (callback != null) {
                    mCore.getCallbackHandler().post(callback::onSuccess);
                }
                noticeTotalUnreadCountChange();
                ConversationInfo currentInfo = mCore.getDbManager().getConversationInfo(conversation);
                if (currentInfo != null && mListenerMap != null) {
                    List<ConversationInfo> list = new ArrayList<>();
                    list.add(currentInfo);
                    for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                        mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(list));
                    }
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-ClearUnread", "fail, code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
                }
            }
        });
    }

    @Override
    public void clearTotalUnreadCount(ISimpleCallback callback) {
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-ClearTotal", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        long time = Math.max(mCore.getMessageSendSyncTime(), mCore.getMessageReceiveTime());
        mCore.getWebSocket().clearTotalUnreadCount(mCore.getUserId(), time, new WebSocketTimestampCallback() {
            @Override
            public void onSuccess(long timestamp) {
                JLogger.i("CONV-ClearTotal", "success");
                mMessageManager.updateMessageSendSyncTime(timestamp);
                mCore.getDbManager().clearTotalUnreadCount();
                clearMentionInfo();
                mCore.getDbManager().clearUnreadTag();
                noticeTotalUnreadCountChange();
                if (callback != null) {
                    mCore.getCallbackHandler().post(callback::onSuccess);
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-ClearTotal", "fail, code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
                }
            }
        });
    }

    @Override
    public void setUnread(Conversation conversation, ISimpleCallback callback) {
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-SetUnread", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        mCore.getWebSocket().setUnread(conversation, mCore.getUserId(), new WebSocketTimestampCallback() {
            @Override
            public void onSuccess(long timestamp) {
                JLogger.i("CONV-SetUnread", "success");
                mMessageManager.updateMessageSendSyncTime(timestamp);
                setDBUnreadAndNotice(conversation);
                if (callback != null) {
                    mCore.getCallbackHandler().post(callback::onSuccess);
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-SetUnread", "fail, code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
                }
            }
        });
    }

    @Override
    public void createConversationTag(String tagId, String tagName, ISimpleCallback callback) {
        if (TextUtils.isEmpty(tagId)) {
            JLogger.e("CONV-CreateTag", "invalid param");
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(JErrorCode.INVALID_PARAM));
            }
            return;
        }
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-CreateTag", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        if (tagName == null) {
            tagName = "";
        }
        String finalTagName = tagName;
        mCore.getWebSocket().createConversationTag(tagId, tagName, mCore.getUserId(), new WebSocketTimestampCallback() {
            @Override
            public void onSuccess(long timestamp) {
                JLogger.i("CONV-CreateTag", "success");
                mMessageManager.updateMessageSendSyncTime(timestamp);
                ConversationTagInfo tagInfo = new ConversationTagInfo();
                tagInfo.setTagId(tagId);
                tagInfo.setName(finalTagName);
                tagInfo.setType(ConversationTagInfo.TagType.USER);
                mCore.getDbManager().createConversationTag(tagInfo);
                if (callback != null) {
                    mCore.getCallbackHandler().post(callback::onSuccess);
                }
                if (mTagListenerMap != null) {
                    for (Map.Entry<String, IConversationTagListener> entry : mTagListenerMap.entrySet()) {
                        mCore.getCallbackHandler().post(() -> entry.getValue().onTagCreate(tagInfo));
                    }
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-CreateTag", "error code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> {
                        callback.onError(errorCode);
                    });
                }
            }
        });

    }

    @Override
    public void destroyConversationTag(String tagId, ISimpleCallback callback) {
        if (TextUtils.isEmpty(tagId)) {
            JLogger.e("CONV-DestroyTag", "invalid param");
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(JErrorCode.INVALID_PARAM));
            }
            return;
        }
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-DestroyTag", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        mCore.getWebSocket().destroyConversationTag(tagId, mCore.getUserId(), new WebSocketTimestampCallback() {
            @Override
            public void onSuccess(long timestamp) {
                JLogger.i("CONV-DestroyTag", "success");
                mMessageManager.updateMessageSendSyncTime(timestamp);
                mCore.getDbManager().destroyConversationTag(tagId);
                if (callback != null) {
                    mCore.getCallbackHandler().post(callback::onSuccess);
                }
                if (mTagListenerMap != null) {
                    for (Map.Entry<String, IConversationTagListener> entry : mTagListenerMap.entrySet()) {
                        mCore.getCallbackHandler().post(() -> entry.getValue().onTagDestroy(tagId));
                    }
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-DestroyTag", "error code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> {
                        callback.onError(errorCode);
                    });
                }
            }
        });

    }

    @Override
    public void updateConversationTagName(String tagId, String tagName, ISimpleCallback callback) {
        if (TextUtils.isEmpty(tagId)) {
            JLogger.e("CONV-UpdateTag", "invalid param");
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(JErrorCode.INVALID_PARAM));
            }
            return;
        }
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-UpdateTag", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        if (tagName == null) {
            tagName = "";
        }
        String finalTagName = tagName;
        mCore.getWebSocket().updateConversationTagName(tagId, tagName, mCore.getUserId(), new WebSocketTimestampCallback() {
            @Override
            public void onSuccess(long timestamp) {
                JLogger.i("CONV-UpdateTag", "success");
                mMessageManager.updateMessageSendSyncTime(timestamp);
                mCore.getDbManager().updateConversationTagName(tagId, finalTagName);
                if (callback != null) {
                    mCore.getCallbackHandler().post(callback::onSuccess);
                }
                if (mTagListenerMap != null) {
                    for (Map.Entry<String, IConversationTagListener> entry : mTagListenerMap.entrySet()) {
                        mCore.getCallbackHandler().post(() -> entry.getValue().onTagNameUpdate(tagId, finalTagName));
                    }
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-UpdateTag", "error code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> {
                        callback.onError(errorCode);
                    });
                }
            }
        });
    }

    @Override
    public List<ConversationTagInfo> getCachedConversationTagList() {
        return mCore.getDbManager().getConversationTagInfoList();
    }

    @Override
    public void getConversationTagList(JIMConst.IResultListCallback<ConversationTagInfo> callback) {
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-FetchTag", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        mCore.getWebSocket().getConversationTagList(mCore.getUserId(), new WebSocketDataCallback<List<ConversationTagInfo>>() {
            @Override
            public void onSuccess(List<ConversationTagInfo> data) {
                JLogger.i("CONV-FetchTag", "success");
                mCore.getDbManager().clearConversationTags();
                for (ConversationTagInfo tagInfo : data) {
                    mCore.getDbManager().createConversationTag(tagInfo);
                }
                if (callback != null) {
                    mCore.getCallbackHandler().post(new Runnable() {
                        @Override
                        public void run() {
                            callback.onSuccess(data, true);
                        }
                    });
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-FetchTag", "error code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> {
                        callback.onError(errorCode);
                    });
                }
            }
        });
    }

    @Override
    public List<ConversationTagInfo> getTagsForConversation(Conversation conversation) {
        if (conversation == null || TextUtils.isEmpty(conversation.getConversationId())) {
            return new ArrayList<>();
        }
        return mCore.getDbManager().getTagsForConversation(conversation);
    }

    @Override
    public void addConversationsToTag(List<Conversation> conversations, String tagId, ISimpleCallback callback) {
        if (conversations == null
        || conversations.isEmpty()
        || TextUtils.isEmpty(tagId)) {
            JLogger.e("CONV-TagAdd", "invalid param");
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(JErrorCode.INVALID_PARAM));
            }
            return;
        }
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-TagAdd", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        mCore.getWebSocket().addConversationsToTag(conversations, tagId, mCore.getUserId(), new WebSocketTimestampCallback() {
            @Override
            public void onSuccess(long timestamp) {
                JLogger.i("CONV-TagAdd", "success");
                mMessageManager.updateMessageSendSyncTime(timestamp);
                mCore.getDbManager().addConversationsToTag(conversations, tagId);
                if (callback != null) {
                    mCore.getCallbackHandler().post(callback::onSuccess);
                }
                if (mTagListenerMap != null) {
                    for (Map.Entry<String, IConversationTagListener> entry : mTagListenerMap.entrySet()) {
                        mCore.getCallbackHandler().post(() -> entry.getValue().onConversationsAddToTag(tagId, conversations));
                    }
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-TagAdd", "error code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> {
                        callback.onError(errorCode);
                    });
                }
            }
        });
    }

    @Override
    public void removeConversationsFromTag(List<Conversation> conversations, String tagId, ISimpleCallback callback) {
        if (conversations == null
                || conversations.isEmpty()
                || TextUtils.isEmpty(tagId)) {
            JLogger.e("CONV-TagRemove", "invalid param");
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(JErrorCode.INVALID_PARAM));
            }
            return;
        }
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-TagRemove", "fail, code is " + errorCode);
            if (callback != null) {
                mCore.getCallbackHandler().post(() -> callback.onError(errorCode));
            }
            return;
        }
        mCore.getWebSocket().removeConversationsFromTag(conversations, tagId, mCore.getUserId(), new WebSocketTimestampCallback() {
            @Override
            public void onSuccess(long timestamp) {
                JLogger.i("CONV-TagRemove", "success");
                mMessageManager.updateMessageSendSyncTime(timestamp);
                mCore.getDbManager().removeConversationsFromTag(conversations, tagId);
                if (callback != null) {
                    mCore.getCallbackHandler().post(callback::onSuccess);
                }
                if (mTagListenerMap != null) {
                    for (Map.Entry<String, IConversationTagListener> entry : mTagListenerMap.entrySet()) {
                        mCore.getCallbackHandler().post(() -> entry.getValue().onConversationsRemoveFromTag(tagId, conversations));
                    }
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-TagRemove", "error code is " + errorCode);
                if (callback != null) {
                    mCore.getCallbackHandler().post(() -> {
                        callback.onError(errorCode);
                    });
                }
            }
        });
    }

    @Override
    public void setTopConversationsOrderType(JIMConst.TopConversationsOrderType type) {
        mCore.getDbManager().setTopConversationsOrderType(type);
    }

    @Override
    public void addListener(String key, IConversationListener listener) {
        if (listener == null || TextUtils.isEmpty(key)) {
            return;
        }
        if (mListenerMap == null) {
            mListenerMap = new ConcurrentHashMap<>();
        }
        mListenerMap.put(key, listener);
    }

    @Override
    public void removeListener(String key) {
        if (!TextUtils.isEmpty(key) && mListenerMap != null) {
            mListenerMap.remove(key);
        }
    }

    @Override
    public void addSyncListener(String key, IConversationSyncListener listener) {
        if (listener == null || TextUtils.isEmpty(key)) {
            return;
        }
        if (mSyncListenerMap == null) {
            mSyncListenerMap = new ConcurrentHashMap<>();
        }
        mSyncListenerMap.put(key, listener);
    }

    @Override
    public void removeSyncListener(String key) {
        if (!TextUtils.isEmpty(key) && mSyncListenerMap != null) {
            mSyncListenerMap.remove(key);
        }
    }

    @Override
    public void addTagListener(String key, IConversationTagListener listener) {
        if (listener == null || TextUtils.isEmpty(key)) {
            return;
        }
        if (mTagListenerMap == null) {
            mTagListenerMap = new ConcurrentHashMap<>();
        }
        mTagListenerMap.put(key, listener);
    }

    @Override
    public void removeTagListener(String key) {
        if (!TextUtils.isEmpty(key) && mTagListenerMap != null) {
            mTagListenerMap.remove(key);
        }
    }

    public void connectSuccess() {
        mSyncProcessing = true;
    }

    public void syncConversations(ICompleteCallback callback) {
        mSyncProcessing = true;
        internalSyncConversations(callback);
    }

    @Override
    public void onMessageSave(ConcreteMessage message) {
        addOrUpdateConversationIfNeed(message);
    }

    @Override
    public void onMessageSend(ConcreteMessage message) {
        addOrUpdateConversationIfNeed(message);
        updateSyncTime(message.getTimestamp());
    }

    @Override
    public void onMessageReceive(List<ConcreteMessage> messages) {
        if (messages.isEmpty()) return;

        addOrUpdateConversationIfNeed(messages);
        updateSyncTime(messages.get(messages.size() - 1).getTimestamp());
        noticeTotalUnreadCountChange();
    }

    @Override
    public void onMessagesRead(Conversation conversation, List<String> messageIds) {
        // Validate input
        if (conversation == null) return;
        if (messageIds == null || messageIds.isEmpty()) return;
        //Query the conversation
        ConversationInfo conversationInfo = getConversationInfo(conversation);
        if (conversationInfo == null) return;

        boolean hasUpdate = false;
        if (conversation.getConversationType() == Conversation.ConversationType.GROUP
                && conversationInfo.getMentionInfo() != null
                && conversationInfo.getMentionInfo().getMentionMsgList() != null) {
            List<ConversationMentionInfo.MentionMsg> mentionMessages =
                    conversationInfo.getMentionInfo().getMentionMsgList();
            boolean mentionUpdated = false;
            for (String messageId : messageIds) {
                if (messageId == null || messageId.isEmpty()) {
                    continue;
                }
                for (int i = mentionMessages.size() - 1; i >= 0; i--) {
                    ConversationMentionInfo.MentionMsg mentionMessage = mentionMessages.get(i);
                    if (mentionMessage != null && messageId.equals(mentionMessage.getMsgId())) {
                        mentionMessages.remove(i);
                        mentionUpdated = true;
                    }
                }
            }
            if (mentionUpdated) {
                if (mentionMessages.isEmpty()) {
                    conversationInfo.setMentionInfo(null);
                    mCore.getDbManager().setMentionInfo(conversation, "");
                } else {
                    mCore.getDbManager().setMentionInfo(
                            conversation, conversationInfo.getMentionInfo().encodeToJson());
                }
                hasUpdate = true;
            }
        }

        Message lastMessage = conversationInfo.getLastMessage();
        String lastMessageId = lastMessage == null ? null : lastMessage.getMessageId();
        if (lastMessage != null
                && !lastMessage.isHasRead()
                && lastMessageId != null
                && !lastMessageId.isEmpty()
                && messageIds.contains(lastMessageId)) {
            lastMessage.setHasRead(true);
            mCore.getDbManager().updateConversationLastMessageHasRead(
                    conversation, lastMessageId, true);
            hasUpdate = true;
        }
        if (hasUpdate && mListenerMap != null) {
            List<ConversationInfo> result = new ArrayList<>();
            result.add(conversationInfo);
            for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(result));
            }
        }
    }

    @Override
    public void onMessagesSetState(Conversation conversation, long clientMsgNo, Message.MessageState state) {
        // Validate input
        if (conversation == null) return;
        if (clientMsgNo < 0 || state == null) return;
        //Query the conversation
        ConversationInfo conversationInfo = getConversationInfo(conversation);
        if (conversationInfo == null || conversationInfo.getLastMessage() == null || conversationInfo.getLastMessage().getClientMsgNo() < 0)
            return;
        //Check whether the conversation needs to be updated
        if (clientMsgNo == conversationInfo.getLastMessage().getClientMsgNo()) {
            //Update conversationInfo
            conversationInfo.getLastMessage().setState(state);
            // Update the database
            mCore.getDbManager().updateConversationLastMessageState(conversation, conversationInfo.getLastMessage().getClientMsgNo(), state);
            //Run the callback
            if (mListenerMap != null) {
                List<ConversationInfo> result = new ArrayList<>();
                result.add(conversationInfo);
                for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                    mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(result));
                }
            }
        }
    }

    @Override
    public void onMessageRemove(Conversation conversation, List<ConcreteMessage> removedMessages, ConcreteMessage lastMessage) {
        updateConversationAfterRemove(conversation, removedMessages, lastMessage);
    }

    @Override
    public void onMessageClear(Conversation conversation, long startTime, String sendUserId, ConcreteMessage lastMessage) {
        if (startTime <= mCore.getConversationSyncTime()) {
            return;
        }
        updateConversationAfterClear(conversation, startTime, sendUserId, lastMessage);
    }

    @Override
    public void onConversationsAdd(ConcreteConversationInfo conversationInfo) {
        doConversationsAdd(conversationInfo);
    }

    @Override
    public void onConversationsDelete(List<Conversation> conversations) {
        List<ConversationInfo> results = new ArrayList<>();
        for (Conversation conversation : conversations) {
            ConversationInfo info = new ConversationInfo();
            info.setConversation(conversation);
            results.add(info);
        }
        if (mListenerMap != null) {
            for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoDelete(results));
            }
        }
    }

    @Override
    public void onConversationsUpdate(String updateType, List<ConcreteConversationInfo> conversations) {
        if (updateType == null) return;
        if (conversations == null) return;
        //Track whether the total unread count changed
        boolean totalUnreadCountHasChanged = false;
        //Declare a list to hold updated conversations
        List<ConversationInfo> infoList = new ArrayList<>();
        //Iterate over the conversations that need updates
        boolean hasUpdate; //Track whether the current conversation changed
        for (int i = 0; i < conversations.size(); i++) {
            //Track whether the current conversation changed
            hasUpdate = true;
            ConcreteConversationInfo conversation = conversations.get(i);
            switch (updateType) {
                case ClearUnreadMessage.CONTENT_TYPE:
                    if (!totalUnreadCountHasChanged) totalUnreadCountHasChanged = true;
                    mCore.getDbManager().clearUnreadCount(conversation.getConversation(), conversation.getLastReadMessageIndex());
                    if (mCore.getMentionClearType() == 0) {
                        mCore.getDbManager().setMentionInfo(conversation.getConversation(), "");
                    }
                    mCore.getDbManager().setUnread(conversation.getConversation(), false);
                    break;
                case TopConvMessage.CONTENT_TYPE:
                    mCore.getDbManager().setTop(conversation.getConversation(), conversation.isTop(), conversation.getTopTime());
                    break;
                case UnDisturbConvMessage.CONTENT_TYPE:
                    if (!totalUnreadCountHasChanged) totalUnreadCountHasChanged = true;
                    mCore.getDbManager().setMute(conversation.getConversation(), conversation.isMute());
                    break;
                default:
                    hasUpdate = false;
                    break;
            }
            if (hasUpdate) {
                ConversationInfo info = mCore.getDbManager().getConversationInfo((conversation.getConversation()));
                if (info != null) {
                    infoList.add(info);
                }
            }
        }
        //Notify conversation updates
        if (!infoList.isEmpty() && mListenerMap != null) {
            for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(infoList));
            }
        }
        //Notify total unread count update
        if (totalUnreadCountHasChanged) noticeTotalUnreadCountChange();
    }

    @Override
    public void onConversationsClearTotalUnread(long clearTime) {
        mCore.getDbManager().clearTotalUnreadCount();
        clearMentionInfo();
        mCore.getDbManager().clearUnreadTag();
        noticeTotalUnreadCountChange();
    }

    private void clearMentionInfo() {
        if (mCore.getMentionClearType() == 0) {
            mCore.getDbManager().clearMentionInfo();
        }
    }

    @Override
    public void onConversationSetUnread(Conversation conversation) {
        setDBUnreadAndNotice(conversation);
    }

    @Override
    public void onMessageUpdate(ConcreteMessage message) {
        long now = mCore.getCurrentTime();
        ConcreteMessage lastMessage = (ConcreteMessage)mCore.getDbManager().getLastMessage(message.getConversation(), now);
        if (lastMessage.getClientMsgNo() == message.getClientMsgNo()) {
            mCore.getDbManager().updateLastMessageWithoutIndex(lastMessage);
            ConversationInfo info = mCore.getDbManager().getConversationInfo(message.getConversation());
            if (info != null && mListenerMap != null) {
                List<ConversationInfo> l = new ArrayList<>(Collections.singleton(info));
                for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                    mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(l));
                }
            }
        }
    }

    @Override
    public void onConversationsAddToTag(String tagId, List<Conversation> conversations) {
        if (mTagListenerMap != null) {
            for (Map.Entry<String, IConversationTagListener> entry : mTagListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onConversationsAddToTag(tagId, conversations));
            }
        }
    }

    @Override
    public void onConversationsRemoveFromTag(String tagId, List<Conversation> conversations) {
        if (mTagListenerMap != null) {
            for (Map.Entry<String, IConversationTagListener> entry : mTagListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onConversationsRemoveFromTag(tagId, conversations));
            }
        }
    }

    @Override
    public void onConversationTagCreate(ConversationTagInfo tagInfo) {
        if (mTagListenerMap != null) {
            for (Map.Entry<String, IConversationTagListener> entry : mTagListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onTagCreate(tagInfo));
            }
        }
    }

    @Override
    public void onConversationTagDestroy(String tagId) {
        if (mTagListenerMap != null) {
            for (Map.Entry<String, IConversationTagListener> entry : mTagListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onTagDestroy(tagId));
            }
        }
    }

    @Override
    public void onConversationTagNameUpdate(String tagId, String name) {
        if (mTagListenerMap != null) {
            for (Map.Entry<String, IConversationTagListener> entry : mTagListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onTagNameUpdate(tagId, name));
            }
        }
    }

    public interface ICompleteCallback {
        void onComplete();
    }

    private void internalSyncConversations(ICompleteCallback callback) {
        if (mCore.getWebSocket() == null) {
            int errorCode = JErrorCode.CONNECTION_UNAVAILABLE;
            JLogger.e("CONV-Sync", "fail, code is " + errorCode);
            if (callback != null) {
                callback.onComplete();
            }
            return;
        }
        JLogger.i("CONV-Sync", "sync time is " + mCore.getConversationSyncTime());
        mCore.getWebSocket().syncConversations(mCore.getConversationSyncTime(), CONVERSATION_SYNC_COUNT, mCore.getUserId(), new SyncConversationsCallback() {
            @Override
            public void onSuccess(List<ConcreteConversationInfo> conversationInfoList, List<ConcreteConversationInfo> deleteConversationInfoList, boolean isFinished) {
                JLogger.i("CONV-Sync", "success, conversation count is " + (conversationInfoList == null ? 0 : conversationInfoList.size()) + ", delete count is " + (deleteConversationInfoList == null ? 0 : deleteConversationInfoList.size()));
                mIntervalGenerator.reset();
                long syncTime = 0;
                if (conversationInfoList != null && !conversationInfoList.isEmpty()) {
                    updateUserInfo(conversationInfoList);
                    updateConversationTag(conversationInfoList);
                    ConcreteConversationInfo last = conversationInfoList.get(conversationInfoList.size() - 1);
                    if (last.getSyncTime() > syncTime) {
                        syncTime = last.getSyncTime();
                    }
                    mCore.getDbManager().insertConversations(conversationInfoList, (insertList, updateList) -> {
                        if (!insertList.isEmpty()) {
                            if (mListenerMap != null) {
                                List<ConversationInfo> l = new ArrayList<>(insertList);
                                for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                                    mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoAdd(l));
                                }
                            }
                        }
                        if (!updateList.isEmpty()) {
                            if (mListenerMap != null) {
                                List<ConversationInfo> l = new ArrayList<>(updateList);
                                for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                                    mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(l));

                                }
                            }
                        }
                    });
                    noticeTotalUnreadCountChange();
                }
                if (deleteConversationInfoList != null && !deleteConversationInfoList.isEmpty()) {
                    updateUserInfo(deleteConversationInfoList);
                    updateConversationTag(deleteConversationInfoList);
                    ConcreteConversationInfo last = deleteConversationInfoList.get(deleteConversationInfoList.size() - 1);
                    if (last.getSyncTime() > syncTime) {
                        syncTime = last.getSyncTime();
                    }
                    List<Conversation> deleteConversationList = new ArrayList<>();
                    for (ConcreteConversationInfo info : deleteConversationInfoList) {
                        deleteConversationList.add(info.getConversation());
                    }
                    mCore.getDbManager().deleteConversationInfo(deleteConversationList);
                    List<ConversationInfo> l = new ArrayList<>(deleteConversationInfoList);
                    if (mListenerMap != null) {
                        for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                            mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoDelete(l));
                        }
                    }
                }
                if (syncTime > 0) {
                    mCore.setConversationSyncTime(syncTime);
                }
                if (!isFinished) {
                    internalSyncConversations(callback);
                } else {
                    mSyncProcessing = false;
                    if (mCachedSyncTime > 0) {
                        mCore.setConversationSyncTime(mCachedSyncTime);
                        mCachedSyncTime = -1;
                    }
                    if (mSyncListenerMap != null) {
                        for (Map.Entry<String, IConversationSyncListener> entry : mSyncListenerMap.entrySet()) {
                            mCore.getCallbackHandler().post(() -> entry.getValue().onConversationSyncComplete());
                        }
                    }
                    if (callback != null) {
                        callback.onComplete();
                    }
                }
            }

            @Override
            public void onError(int errorCode) {
                JLogger.e("CONV-Sync", "fail, code is " + errorCode);

                if (mSyncRetryTimer != null) {
                    return;
                }
                mSyncRetryTimer = new Timer();
                mSyncRetryTimer.schedule(new TimerTask() {
                    @Override
                    public void run() {
                        stopSyncTimer();
                        internalSyncConversations(callback);
                    }
                }, mIntervalGenerator.getNextInterval());
            }
        });
    }

    private void stopSyncTimer() {
        if (mSyncRetryTimer != null) {
            mSyncRetryTimer.cancel();
            mSyncRetryTimer = null;
        }
    }

    private void addOrUpdateConversationIfNeed(ConcreteMessage message) {
        List<ConcreteMessage> singleMessageList = new ArrayList<>();
        singleMessageList.add(message);
        addOrUpdateConversationIfNeed(singleMessageList);
    }

    private void addOrUpdateConversationIfNeed(List<ConcreteMessage> messages) {
        //Process messages one by one
        Map<Conversation, ConcreteConversationInfo> conversationInfoMap = new HashMap<>();
        Map<Conversation, List<ConversationTagInfo>> newTagInfoListMap = new HashMap<>();
        for (ConcreteMessage message : messages) {
            if (message.getTimestamp() <= mCore.getConversationSyncTime()) {
                continue;
            }
            processSingleMessage(message, conversationInfoMap);
            if (message.getDirection() == Message.MessageDirection.RECEIVE) {
                newTagInfoListMap.put(message.getConversation(), message.getConversationTagInfoList() == null ? new ArrayList<>() : message.getConversationTagInfoList());
            }
        }
        //Update conversation tags if needed
        updateConversationTagsIfNeed(newTagInfoListMap);
        if (conversationInfoMap.isEmpty()) return;
        //Update the database in one batch
        mCore.getDbManager().insertConversations(new ArrayList<>(conversationInfoMap.values()), (insertList, updateList) -> {
            //Notify callbacks
            if (mListenerMap == null) return;
            if (!insertList.isEmpty()) {
                List<ConversationInfo> l = new ArrayList<>(insertList);
                for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                    mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoAdd(l));
                }
            }
            if (!updateList.isEmpty()) {
                List<ConversationInfo> l = new ArrayList<>(updateList);
                for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                    mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(l));

                }
            }
        });
    }

    //Update conversation tags when receiving messages carrying tag information
    private void updateConversationTagsIfNeed(Map<Conversation, List<ConversationTagInfo>> newTagInfoListMap) {
        List<ConcreteConversationInfo> tagUpdateConversations = new ArrayList<>();
        Map<String, List<Conversation>> addedTagConversationMap = new HashMap<>();
        Map<String, List<Conversation>> removedTagConversationMap = new HashMap<>();
        for (Map.Entry<Conversation, List<ConversationTagInfo>> entry : newTagInfoListMap.entrySet()) {
            Conversation conversation = entry.getKey();
            List<ConversationTagInfo> newTagInfoList = entry.getValue();
            List<ConversationTagInfo> localTagInfoList = getTagsForConversation(conversation);
            Set<String> localTagIdSet = new HashSet<>();
            for (ConversationTagInfo tagInfo : localTagInfoList) {
                if (!TextUtils.isEmpty(tagInfo.getTagId())) {
                    localTagIdSet.add(tagInfo.getTagId());
                }
            }
            Set<String> newTagIdSet = new HashSet<>();
            for (ConversationTagInfo tagInfo : newTagInfoList) {
                if (!TextUtils.isEmpty(tagInfo.getTagId())) {
                    newTagIdSet.add(tagInfo.getTagId());
                }
            }
            if (localTagIdSet.equals(newTagIdSet)) {
                continue;
            }
            Set<String> addedTagIdSet = new HashSet<>(newTagIdSet);
            addedTagIdSet.removeAll(localTagIdSet);
            Set<String> removedTagIdSet = new HashSet<>(localTagIdSet);
            removedTagIdSet.removeAll(newTagIdSet);

            ConcreteConversationInfo tagConversationInfo = new ConcreteConversationInfo();
            tagConversationInfo.setConversation(conversation);
            tagConversationInfo.setTagInfoList(newTagInfoList);
            tagUpdateConversations.add(tagConversationInfo);

            for (ConversationTagInfo tagInfo : newTagInfoList) {
                if (addedTagIdSet.contains(tagInfo.getTagId())) {
                    List<Conversation> conversationList = addedTagConversationMap.get(tagInfo.getTagId());
                    if (conversationList == null) {
                        conversationList = new ArrayList<>();
                        addedTagConversationMap.put(tagInfo.getTagId(), conversationList);
                    }
                    conversationList.add(conversation);
                }
            }
            for (ConversationTagInfo tagInfo : localTagInfoList) {
                if (removedTagIdSet.contains(tagInfo.getTagId())) {
                    List<Conversation> conversationList = removedTagConversationMap.get(tagInfo.getTagId());
                    if (conversationList == null) {
                        conversationList = new ArrayList<>();
                        removedTagConversationMap.put(tagInfo.getTagId(), conversationList);
                    }
                    conversationList.add(conversation);
                }
            }
        }
        if (tagUpdateConversations.isEmpty()) return;
        mCore.getDbManager().updateConversationTag(tagUpdateConversations);
        if (mTagListenerMap != null) {
            for (Map.Entry<String, IConversationTagListener> listenerEntry : mTagListenerMap.entrySet()) {
                for (Map.Entry<String, List<Conversation>> addEntry : addedTagConversationMap.entrySet()) {
                    mCore.getCallbackHandler().post(() -> listenerEntry.getValue().onConversationsAddToTag(addEntry.getKey(), addEntry.getValue()));
                }
                for (Map.Entry<String, List<Conversation>> removeEntry : removedTagConversationMap.entrySet()) {
                    mCore.getCallbackHandler().post(() -> listenerEntry.getValue().onConversationsRemoveFromTag(removeEntry.getKey(), removeEntry.getValue()));
                }
            }
        }
    }

    //Common method for handling a single message
    private void processSingleMessage(ConcreteMessage message, Map<Conversation, ConcreteConversationInfo> conversationInfoMap) {
        //Extract ConversationMentionInfo
        ConversationMentionInfo mentionInfo = getConversationMentionInfo(message);
        //Check whether this is a broadcast message
        boolean isBroadcast = (message.getFlags() & MessageContent.MessageFlag.IS_BROADCAST.getValue()) != 0;
        //Query the conversation
        ConcreteConversationInfo info = conversationInfoMap.get(message.getConversation());
        if (info == null) {
            info = (ConcreteConversationInfo) getConversationInfo(message.getConversation());
            if (info != null) conversationInfoMap.put(message.getConversation(), info);
        }
        //If the conversation does not exist
        if (info == null) {
            info = new ConcreteConversationInfo();
            info.setConversation(message.getConversation());
            if (isBroadcast && message.getDirection() == Message.MessageDirection.SEND) {
                info.setSortTime(0);
            } else {
                info.setSortTime(message.getTimestamp());
            }
            info.setLastMessage(message);
            if (message.getMsgIndex() > 0) {
                info.setLastMessageIndex(message.getMsgIndex());
                info.setLastReadMessageIndex(message.getMsgIndex() - 1);
                info.setUnreadCount(1);
            }
            if (mentionInfo != null) {
                info.setMentionInfo(mentionInfo);
            }
            info.setMute(message.isMute());
            conversationInfoMap.put(message.getConversation(), info);
            return;
        }
        //If the conversation exists
        //Update mention info
        if (mentionInfo != null && mentionInfo.getMentionMsgList() != null) {
            if (info.getMentionInfo() != null && info.getMentionInfo().getMentionMsgList() != null) {
                for (ConversationMentionInfo.MentionMsg existingMsg : info.getMentionInfo().getMentionMsgList()) {
                    if (!mentionInfo.getMentionMsgList().contains(existingMsg)) {
                        mentionInfo.getMentionMsgList().add(existingMsg);
                    }
                }
            }
            info.setMentionInfo(mentionInfo);
        }
        //Update unread count
        if (message.getMsgIndex() > 0) {
            info.setLastMessageIndex(message.getMsgIndex());
            int unreadCount = (int) (info.getLastMessageIndex() - info.getLastReadMessageIndex());
            info.setUnreadCount(unreadCount);
        }
        //Update sorting
        if (!isBroadcast || message.getDirection() != Message.MessageDirection.SEND) {
            info.setSortTime(message.getTimestamp());
        }
        info.setMute(message.isMute());
        //Update the latest message
        info.setLastMessage(message);
    }

    //Extract ConversationMentionInfo
    private ConversationMentionInfo getConversationMentionInfo(ConcreteMessage message) {
        boolean hasMention = false;
        //Handle mentions only for received messages
        if (Message.MessageDirection.RECEIVE == message.getDirection() && message.hasMentionInfo()) {
            if (MessageMentionInfo.MentionType.ALL == message.getMentionInfo().getType() || MessageMentionInfo.MentionType.ALL_AND_SOMEONE == message.getMentionInfo().getType()) {
                hasMention = true;
            } else if (MessageMentionInfo.MentionType.SOMEONE == message.getMentionInfo().getType() && message.getMentionInfo().getTargetUsers() != null) {
                for (UserInfo userInfo : message.getMentionInfo().getTargetUsers()) {
                    if (userInfo.getUserId() != null && userInfo.getUserId().equals(mCore.getUserId())) {
                        hasMention = true;
                        break;
                    }
                }
            }
        }
        if (!hasMention) return null;
        ConversationMentionInfo.MentionMsg mentionMsg = new ConversationMentionInfo.MentionMsg();
        mentionMsg.setSenderId(message.getSenderUserId());
        mentionMsg.setMsgId(message.getMessageId());
        mentionMsg.setMsgTime(message.getTimestamp());
        mentionMsg.setType(message.getMentionInfo().getType());
        ConversationMentionInfo mentionInfo = new ConversationMentionInfo();
        mentionInfo.setMentionMsgList(new ArrayList<>());
        mentionInfo.getMentionMsgList().add(mentionMsg);
        return mentionInfo;
    }

    private void updateConversationAfterRemove(Conversation
                                                       conversation, List<ConcreteMessage> removedMessages, ConcreteMessage lastMessage) {
        //Query the conversation
        ConcreteConversationInfo info = getConversationAfterCommonResolved(conversation, lastMessage);
        // Validate input
        if (info == null) return;
        //Handle mention info
        ConversationUpdater mentionUpdater = () -> {
            //Check whether the conversation needs to be updated
            boolean hasUpdate = false;
            //Update mention info
            if (removedMessages != null && info.getMentionInfo() != null && info.getMentionInfo().getMentionMsgList() != null && !info.getMentionInfo().getMentionMsgList().isEmpty()) {
                //Iterate over removed messages for filtering
                for (ConcreteMessage removedMessage : removedMessages) {
                    if (TextUtils.isEmpty(removedMessage.getMessageId())) continue;
                    //Filter mentionMsg by message ID
                    ConversationMentionInfo.MentionMsg temp = new ConversationMentionInfo.MentionMsg();
                    temp.setMsgId(removedMessage.getMessageId());
                    boolean removeSuccess = info.getMentionInfo().getMentionMsgList().remove(temp);
                    if (removeSuccess && !hasUpdate) hasUpdate = true;
                }
                //Save the updated mention info
                if (hasUpdate) {
                    mCore.getDbManager().setMentionInfo(conversation, info.getMentionInfo().getMentionMsgList().isEmpty() ? "" : info.getMentionInfo().encodeToJson());
                    if (info.getMentionInfo().getMentionMsgList().isEmpty()) {
                        info.setMentionInfo(null);
                    }
                }
            }
            return hasUpdate;
        };
        //Call the common method to update the conversation
        updateConversationLastMessage(info, lastMessage, mentionUpdater);
    }

    private void updateConversationAfterClear(Conversation conversation, long startTime, String
            sendUserId, ConcreteMessage lastMessage) {
        //Query the conversation
        ConcreteConversationInfo info = getConversationAfterCommonResolved(conversation, lastMessage);
        // Validate input
        if (info == null) return;
        //Handle mention info
        ConversationUpdater mentionUpdater = () -> {
            //Check whether the conversation needs to be updated
            boolean hasUpdate = false;
            //Update mention info
            if (info.getMentionInfo() != null && info.getMentionInfo().getMentionMsgList() != null && !info.getMentionInfo().getMentionMsgList().isEmpty()) {
                //Iterate over the mention list for filtering
                for (int i = info.getMentionInfo().getMentionMsgList().size() - 1; i >= 0; i--) {
                    ConversationMentionInfo.MentionMsg mentionMsg = info.getMentionInfo().getMentionMsgList().get(i);
                    //Filter mentionMsg by sender user ID
                    if (!TextUtils.isEmpty(sendUserId)) {
                        if (sendUserId.equals(mentionMsg.getSenderId()) && startTime > 0 && mentionMsg.getMsgTime() < startTime) {
                            if (!hasUpdate) hasUpdate = true;
                            info.getMentionInfo().getMentionMsgList().remove(i);
                        }
                        continue;
                    }
                    //Filter mentionMsg by message time
                    if (startTime > 0 && mentionMsg.getMsgTime() < startTime) {
                        if (!hasUpdate) hasUpdate = true;
                        info.getMentionInfo().getMentionMsgList().remove(i);
                    }
                }
                //Save the updated mention info
                if (hasUpdate) {
                    mCore.getDbManager().setMentionInfo(conversation, info.getMentionInfo().getMentionMsgList().isEmpty() ? "" : info.getMentionInfo().encodeToJson());
                    if (info.getMentionInfo().getMentionMsgList().isEmpty()) {
                        info.setMentionInfo(null);
                    }
                }
            }
            //Return the result
            return hasUpdate;
        };
        //Call the common method to update the conversation
        updateConversationLastMessage(info, lastMessage, mentionUpdater);
    }

    // Query the conversation and return it after common validation
    private ConcreteConversationInfo getConversationAfterCommonResolved(Conversation
                                                                                conversation, ConcreteMessage lastMessage) {
        // Validate input
        if (conversation == null) return null;
        //Query the conversation
        ConcreteConversationInfo info = (ConcreteConversationInfo) getConversationInfo(conversation);
        //Do nothing if the conversation does not exist
        if (info == null) return null;
        //Return the conversation if the latest message is not null
        if (lastMessage != null) {
            return info;
        }
        // If the latest message is null, update the conversation directly and run the callback
        clearConversationLastMessage(info);
        return null;
    }

    //Clear the conversation latest message
    private void clearConversationLastMessage(ConcreteConversationInfo info) {
        // Update the database
        mCore.getDbManager().clearLastMessage(info.getConversation());
        //Update mention info
        info.setMentionInfo(null);
        //Update the latest message
        info.setLastMessage(null);
        //Run the callback
        if (mListenerMap != null) {
            List<ConversationInfo> result = new ArrayList<>();
            result.add(info);
            for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(result));
            }
        }
    }

    //Common method log for updating conversations
    private void updateConversationLastMessage(ConcreteConversationInfo info, ConcreteMessage
            lastMessage, ConversationUpdater mentionUpdater) {
        //Check whether the conversation latest message changed
        boolean isLastMessageUpdate = info.getLastMessage() == null
                || info.getLastMessage().getClientMsgNo() != lastMessage.getClientMsgNo()
                || !Objects.equals(info.getLastMessage().getContentType(), lastMessage.getContentType())
                || info.getLastMessage().getContent().hashCode() != lastMessage.getContent().hashCode();
        //If the conversation latest message changed, update it
        if (isLastMessageUpdate) {
            mCore.getDbManager().updateLastMessageWithoutIndex(lastMessage);
            info.setLastMessage(lastMessage);
        }
        //Check whether the conversation needs to be updated
        boolean hasUpdate = isLastMessageUpdate;
        // Update mention info
        if (mentionUpdater != null) {
            hasUpdate = mentionUpdater.update() || hasUpdate;
        }
        //Return directly if the conversation does not need to be updated
        if (!hasUpdate) return;
        //Run the callback
        if (mListenerMap != null) {
            List<ConversationInfo> result = new ArrayList<>();
            result.add(info);
            for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(result));
            }
        }
    }

    private void updateSyncTime(long timestamp) {
        if (mSyncProcessing) {
            if (timestamp > mCachedSyncTime) {
                mCachedSyncTime = timestamp;
            }
        } else {
            mCore.setConversationSyncTime(timestamp);
        }
    }

    private void updateUserInfo(List<ConcreteConversationInfo> conversationInfoList) {
        Map<String, GroupInfo> groupInfoMap = new HashMap<>();
        Map<String, UserInfo> userInfoMap = new HashMap<>();
        Map<String, FriendInfo> friendInfoMap = new HashMap<>();
        for (ConcreteConversationInfo info : conversationInfoList) {
            if (info.getGroupInfo() != null && !TextUtils.isEmpty(info.getGroupInfo().getGroupId())) {
                groupInfoMap.put(info.getGroupInfo().getGroupId(), info.getGroupInfo());
            }
            if (info.getTargetUserInfo() != null && !TextUtils.isEmpty(info.getTargetUserInfo().getUserId())) {
                userInfoMap.put(info.getTargetUserInfo().getUserId(), info.getTargetUserInfo());
            }
            if (info.getFriendInfo() != null && !TextUtils.isEmpty(info.getFriendInfo().getUserId())) {
                friendInfoMap.put(info.getFriendInfo().getUserId(), info.getFriendInfo());
            }
            if (info.getMentionUserList() != null) {
                for (UserInfo mentionUserInfo : info.getMentionUserList()) {
                    if (!TextUtils.isEmpty(mentionUserInfo.getUserId())) {
                        userInfoMap.put(mentionUserInfo.getUserId(), mentionUserInfo);
                    }
                }
            }
        }
        mUserInfoManager.insertUserInfoList(new ArrayList<>(userInfoMap.values()));
        mUserInfoManager.insertGroupInfoList(new ArrayList<>(groupInfoMap.values()));
        mUserInfoManager.insertFriendInfoList(new ArrayList<>(friendInfoMap.values()));
    }

    private void noticeTotalUnreadCountChange() {
        int count = mCore.getDbManager().getTotalUnreadCount();
        if (count < 0) {
            return;
        }
        if (mListenerMap != null) {
            for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onTotalUnreadMessageCountUpdate(count));
            }
        }
    }

    private void setDBUnreadAndNotice(Conversation conversation) {
        mCore.getDbManager().setUnread(conversation, true);
        ConversationInfo conversationInfo = mCore.getDbManager().getConversationInfo(conversation);
        if (conversationInfo != null && mListenerMap != null) {
            List<ConversationInfo> list = new ArrayList<>();
            list.add(conversationInfo);
            for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(list));
            }
            if (conversationInfo.getUnreadCount() == 0) {
                noticeTotalUnreadCountChange();
            }
        }
    }

    private ConcreteConversationInfo doConversationsAdd(ConcreteConversationInfo
                                                                conversationInfo) {
        if (conversationInfo == null || conversationInfo.getConversation() == null) return null;

        List<ConcreteConversationInfo> convList = new ArrayList<>();
        convList.add(conversationInfo);

        updateSyncTime(conversationInfo.getSyncTime());
        updateUserInfo(convList);
        updateConversationTag(convList);
        ConcreteConversationInfo old = mCore.getDbManager().getConversationInfo(conversationInfo.getConversation());
        if (old == null) {
            mCore.getDbManager().insertConversations(convList, (insertList, updateList) -> {
                if (!insertList.isEmpty()) {
                    if (mListenerMap != null) {
                        List<ConversationInfo> l = new ArrayList<>(insertList);
                        for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                            mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoAdd(l));
                        }
                    }
                }
            });
            return conversationInfo;
        }
        if (conversationInfo.getSortTime() > old.getSortTime()) {
            mCore.getDbManager().updateSortTime(conversationInfo.getConversation(), conversationInfo.getSortTime());
            old.setSortTime(conversationInfo.getSortTime());
            old.setSyncTime(conversationInfo.getSyncTime());
            if (mListenerMap != null) {
                List<ConversationInfo> l = new ArrayList<>();
                l.add(old);
                for (Map.Entry<String, IConversationListener> entry : mListenerMap.entrySet()) {
                    mCore.getCallbackHandler().post(() -> entry.getValue().onConversationInfoUpdate(l));
                }
            }
        }
        return old;
    }

    private void updateConversationTag(List<ConcreteConversationInfo> conversationInfos) {
        mCore.getDbManager().updateConversationTag(conversationInfos);
    }

    private final JIMCore mCore;
    private final UserInfoManager mUserInfoManager;
    private final MessageManager mMessageManager;
    private ConcurrentHashMap<String, IConversationListener> mListenerMap;
    private ConcurrentHashMap<String, IConversationSyncListener> mSyncListenerMap;
    private ConcurrentHashMap<String, IConversationTagListener> mTagListenerMap;
    private boolean mSyncProcessing = true;
    private long mCachedSyncTime;
    private static final int CONVERSATION_SYNC_COUNT = 100;
    private final IntervalGenerator mIntervalGenerator = new IntervalGenerator();
    private Timer mSyncRetryTimer;

    private interface ConversationUpdater {
        boolean update();
    }
}
