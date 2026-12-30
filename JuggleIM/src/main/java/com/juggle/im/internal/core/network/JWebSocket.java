package com.juggle.im.internal.core.network;

import static com.juggle.im.internal.ConstInternal.SDK_VERSION;

import android.annotation.SuppressLint;
import android.os.Build;
import android.os.Handler;

import androidx.annotation.NonNull;

import com.juggle.im.JErrorCode;
import com.juggle.im.JIMConst;
import com.juggle.im.call.CallConst;
import com.juggle.im.call.internal.model.RtcRoom;
import com.juggle.im.call.model.CallInfo;
import com.juggle.im.call.model.CallMember;
import com.juggle.im.interfaces.IMessageManager;
import com.juggle.im.internal.ConstInternal;
import com.juggle.im.internal.core.network.wscallback.AddConversationCallback;
import com.juggle.im.internal.core.network.wscallback.CallAuthCallback;
import com.juggle.im.internal.core.network.wscallback.ChatroomWebSocketCallback;
import com.juggle.im.internal.core.network.wscallback.GetFavoriteMsgCallback;
import com.juggle.im.internal.core.network.wscallback.GetGlobalMuteCallback;
import com.juggle.im.internal.core.network.wscallback.GetTopMsgCallback;
import com.juggle.im.internal.core.network.wscallback.IWebSocketCallback;
import com.juggle.im.internal.core.network.wscallback.MessageReactionListCallback;
import com.juggle.im.internal.core.network.wscallback.QryHisMsgCallback;
import com.juggle.im.internal.core.network.wscallback.QryUploadFileCredCallback;
import com.juggle.im.internal.core.network.wscallback.RtcRoomListCallback;
import com.juggle.im.internal.core.network.wscallback.SendMessageCallback;
import com.juggle.im.internal.core.network.wscallback.SyncConversationsCallback;
import com.juggle.im.internal.core.network.wscallback.UpdateChatroomAttrCallback;
import com.juggle.im.internal.core.network.wscallback.WebSocketDataCallback;
import com.juggle.im.internal.core.network.wscallback.WebSocketSimpleCallback;
import com.juggle.im.internal.core.network.wscallback.WebSocketTimestampCallback;
import com.juggle.im.internal.model.ChatroomAttributeItem;
import com.juggle.im.internal.model.ConcreteMessage;
import com.juggle.im.internal.model.E2EEInfo;
import com.juggle.im.internal.model.MergeInfo;
import com.juggle.im.internal.model.upload.UploadFileType;
import com.juggle.im.internal.util.JLogger;
import com.juggle.im.internal.util.JUtility;
import com.juggle.im.model.Conversation;
import com.juggle.im.model.ConversationTagInfo;
import com.juggle.im.model.FriendInfo;
import com.juggle.im.model.GroupInfo;
import com.juggle.im.model.GroupMessageReadInfoDetail;
import com.juggle.im.model.MediaMessageContent;
import com.juggle.im.model.Message;
import com.juggle.im.model.MessageContent;
import com.juggle.im.model.TimePeriod;
import com.juggle.im.model.UserInfo;
import com.juggle.im.model.UserStatus;
import com.juggle.im.model.messages.ImageMessage;
import com.juggle.im.model.messages.UnknownMessage;
import com.juggle.im.model.messages.VideoMessage;
import com.juggle.im.push.PushChannel;

import org.java_websocket.exceptions.WebsocketNotConnectedException;
import org.java_websocket.handshake.ServerHandshake;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class JWebSocket implements WebSocketCommandManager.CommandTimeoutListener, JWebSocketClient.IWebSocketClientListener {
    public JWebSocket(Handler sendHandler) {
        mSendHandler = sendHandler;
        mPbData = new PBData();
        mHeartbeatManager = new HeartbeatManager(this);
        mWebSocketCommandManager = new WebSocketCommandManager(this);
        mWebSocketCommandManager.start(false);
        mCompeteWSCList = new ArrayList<>();
        mCompeteStatusList = new ArrayList<>();
    }

    public void connect(String appKey, String token, String deviceId, String packageName, String networkType, String carrier, PushChannel pushChannel, String pushToken, String language, List<String> servers, String signKey, Map<String, String> headers, boolean noKick) {
        JLogger.i("WS-Connect", "appKey is " + JUtility.maskAppKey(appKey) + ", token is " + JUtility.maskToken(token) + ", servers is " + servers);
        mSendHandler.post(() -> {
            mAppKey = appKey;
            mToken = token;
            mDeviceId = deviceId;
            mPackageName = packageName;
            mPushChannel = pushChannel;
            mPushToken = pushToken;
            mNetworkType = networkType;
            mCarrier = carrier;
            mLanguage = language;
            mSignKey = signKey;
            mConnectHeaders = headers;
            mNoKick = noKick;

            resetWebSocketClient();

            for (String server : servers) {
                URI uri = createWebSocketUri(server);
                JWebSocketClient wsc = new JWebSocketClient(uri, JWebSocket.this);
                addConnectHeader(wsc);
                mCompeteWSCList.add(wsc);
                mCompeteStatusList.add(WebSocketStatus.IDLE);
                mExecutorService.execute(wsc::connect);
            }
        });
    }

    public void disconnect(Boolean receivePush) {
        JLogger.i("WS-Disconnect", "receivePush is " + receivePush);
        mSendHandler.post(() -> sendDisconnectMsg(receivePush));
    }

    public void setConnectionListener(IWebSocketConnectListener listener) {
        mConnectListener = listener;
    }

    public void setMessageListener(IWebSocketMessageListener listener) {
        mMessageListener = listener;
    }

    public void setChatroomListener(IWebSocketChatroomListener listener) {
        mChatroomListener = listener;
    }

    public void setCallListener(IWebSocketCallListener listener) {
        mCallListener = listener;
    }

    public void setMessagePreprocessor(IMessageManager.IMessagePreprocessor preprocessor) {
        mPbData.setMessagePreprocessor(preprocessor);
    }

    public void setE2EEProvider(IE2EEProvider provider) {
        mPbData.setE2EEProvider(provider);
    }

    public void sendIMMessage(ConcreteMessage message,
                              MergeInfo mergeInfo,
                              boolean isBroadcast,
                              String userId,
                              byte[] currentPubKey,
                              byte[] currentPriKey,
                              List<E2EEInfo> e2EEInfoList,
                              SendMessageCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] encodeBytes = encodeContentData(message.getContent());
            String contentType;
            if (message.getContent() instanceof UnknownMessage) {
                UnknownMessage unknown = (UnknownMessage) message.getContent();
                contentType = unknown.getMessageType();
            } else {
                contentType = message.getContent().getContentType();
            }

            byte[] bytes = mPbData.sendMessageData(contentType,
                    encodeBytes,
                    message.getContent().getFlags(),
                    message,
                    mergeInfo,
                    isBroadcast,
                    userId,
                    mCmdIndex++,
                    currentPubKey,
                    currentPriKey,
                    e2EEInfoList);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "send message");
            sendWhenOpenInternal(bytes);
        });
    }

    private byte[] encodeContentData(MessageContent content) {
        byte[] encodeBytes;

        if (content instanceof ImageMessage) {
            ImageMessage imageMessage = (ImageMessage) content;
            String local = imageMessage.getLocalPath();
            String thumbnailLocal = imageMessage.getThumbnailLocalPath();
            imageMessage.setLocalPath("");
            imageMessage.setThumbnailLocalPath("");
            encodeBytes = imageMessage.encode();
            imageMessage.setLocalPath(local);
            imageMessage.setThumbnailLocalPath(thumbnailLocal);
        } else if (content instanceof VideoMessage) {
            VideoMessage videoMessage = (VideoMessage) content;
            String local = videoMessage.getLocalPath();
            String snapshotLocal = videoMessage.getSnapshotLocalPath();
            videoMessage.setLocalPath("");
            videoMessage.setSnapshotLocalPath("");
            encodeBytes = videoMessage.encode();
            videoMessage.setLocalPath(local);
            videoMessage.setSnapshotLocalPath(snapshotLocal);
        } else if (content instanceof MediaMessageContent) {
            MediaMessageContent mediaContent = (MediaMessageContent) content;
            String local = mediaContent.getLocalPath();
            mediaContent.setLocalPath("");
            encodeBytes = mediaContent.encode();
            mediaContent.setLocalPath(local);
        } else {
            encodeBytes = content.encode();
        }
        return encodeBytes;
    }

    public void recallMessage(String messageId,
                              Conversation conversation,
                              long timestamp,
                              Map<String, String> extras,
                              WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.recallMessageData(messageId, conversation, timestamp, extras, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "recallMessage, messageId is " + messageId);
            sendWhenOpenInternal(bytes);
        });
    }

    public void updateMessage(String messageId, MessageContent content, Conversation conversation, long timestamp, long msgSeqNo, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] contentBytes = encodeContentData(content);
            String contentType;
            if (content instanceof UnknownMessage) {
                UnknownMessage unknown = (UnknownMessage) content;
                contentType = unknown.getMessageType();
            } else {
                contentType = content.getContentType();
            }
            byte[] bytes = mPbData.updateMessageData(messageId, contentType, contentBytes, conversation, timestamp, msgSeqNo, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "update message, messageId is " + messageId);
            sendWhenOpenInternal(bytes);
        });
    }

    public void syncConversations(long startTime,
                                  int count,
                                  String userId,
                                  SyncConversationsCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.syncConversationsData(startTime, count, userId, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "syncConversations, startTime is " + startTime + ", count is " + count);
            sendWhenOpenInternal(bytes);
        });
    }

    public void syncMessages(long receiveTime,
                             long sendTime,
                             String userId,
                             QryHisMsgCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.syncMessagesData(receiveTime, sendTime, userId, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "syncMessages, receiveTime is " + receiveTime + ", sendTime is " + sendTime);
            sendWhenOpenInternal(bytes);
        });
    }

    public void sendReadReceipt(Conversation conversation,
                                List<String> messageIds,
                                WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.sendReadReceiptData(conversation, messageIds, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "sendReadReceipt");
            sendWhenOpenInternal(bytes);
        });
    }

    public void getGroupMessageReadDetail(Conversation conversation,
                                          String messageId,
                                          WebSocketDataCallback<GroupMessageReadInfoDetail> callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.getGroupMessageReadDetail(conversation, messageId, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "getGroupMessageReadDetail, messageId is " + messageId);
            sendWhenOpenInternal(bytes);
        });
    }

    public void deleteConversationInfo(Conversation conversation,
                                       String userId,
                                       WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.deleteConversationData(conversation, userId, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "getGroupMessageReadDetail, conversation is " + conversation);
            sendWhenOpenInternal(bytes);
        });
    }

    public void clearUnreadCount(Conversation conversation,
                                 String userId,
                                 long msgIndex,
                                 String msgId,
                                 long timestamp,
                                 WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.clearUnreadCountData(conversation, userId, msgIndex, msgId, timestamp, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "clearUnreadCount, conversation is " + conversation + ", msgIndex is " + msgIndex);
            sendWhenOpenInternal(bytes);
        });
    }

    public void clearTotalUnreadCount(String userId, long time, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.clearTotalUnreadCountData(userId, time, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "clearTotalUnreadCount, time is " + time);
            sendWhenOpenInternal(bytes);
        });
    }

    public void addConversationInfo(Conversation conversation, String userId, AddConversationCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.addConversationInfo(conversation, userId, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "addConversationInfo, conversation is " + conversation);
            sendWhenOpenInternal(bytes);
        });
    }

    public void queryHisMsg(Conversation conversation, long startTime, int count, JIMConst.PullDirection direction, List<String> contentTypes, QryHisMsgCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.queryHisMsgData(conversation, startTime, count, direction, contentTypes, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "queryHisMsg, conversation is " + conversation + ", startTime is " + startTime + ", count is " + count + ", direction is " + direction);
            sendWhenOpenInternal(bytes);
        });
    }

    public void queryHisMsgByIds(Conversation conversation, List<String> messageIds, QryHisMsgCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.queryHisMsgDataByIds(conversation, messageIds, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "queryHisMsgByIds, conversation is " + conversation);
            sendWhenOpenInternal(bytes);
        });
    }

    public void setMute(Conversation conversation, boolean isMute, String userId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.disturbData(conversation, userId, isMute, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "setMute, conversation is " + conversation + ", isMute is " + isMute);
            sendWhenOpenInternal(bytes);
        });
    }

    public void setConversationTop(Conversation conversation, boolean isTop, String userId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.topConversationData(conversation, userId, isTop, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "set conversation top, conversation is " + conversation + ", isTop is " + isTop);
            sendWhenOpenInternal(bytes);
        });
    }

    public void setMessageTop(String messageId, Conversation conversation, boolean isTop, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.topMessageData(messageId, conversation, isTop, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "set message top, messageId is " + messageId + ", isTop is " + isTop);
            sendWhenOpenInternal(bytes);
        });
    }

    public void getTopMessage(Conversation conversation, GetTopMsgCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.getTopMessageData(conversation, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "get top message, conversation is " + conversation);
            sendWhenOpenInternal(bytes);
        });
    }

    public void addFavoriteMessages(List<Message> messageList, String userId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.favoriteMessagesData(messageList, true, userId, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "add favorite messages");
            sendWhenOpenInternal(bytes);
        });
    }

    public void removeFavoriteMessages(List<Message> messageList, String userId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.favoriteMessagesData(messageList, false, userId, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "add favorite messages");
            sendWhenOpenInternal(bytes);
        });
    }

    public void getFavoriteMessages(String offset, int limit, String userId, GetFavoriteMsgCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.getFavoriteMessagesData(userId, limit, offset, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "get favorite messages");
            sendWhenOpenInternal(bytes);
        });
    }

    public void setUnread(Conversation conversation, String userId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.markUnread(conversation, userId, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "setUnread, conversation is " + conversation);
            sendWhenOpenInternal(bytes);
        });
    }

    public void getMergedMessageList(String containerMsgId,
                                     long timestamp,
                                     int count,
                                     JIMConst.PullDirection direction,
                                     QryHisMsgCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.getMergedMessageList(containerMsgId, timestamp, count, direction, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "getMergedMessageList, containerMsgId is " + containerMsgId + ", timestamp is " + timestamp + ", count is " + count + ", direction is " + direction);
            sendWhenOpenInternal(bytes);
        });
    }

    public void getMentionMessageList(Conversation conversation,
                                      long time,
                                      int count,
                                      JIMConst.PullDirection direction,
                                      long lastReadIndex,
                                      boolean onlyUnread,
                                      QryHisMsgCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.getMentionMessages(conversation, time, count, direction, lastReadIndex, onlyUnread, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "getMentionMessageList, conversation is " + conversation + ", time is " + time + ", count is " + count + ", direction is " + direction);
            sendWhenOpenInternal(bytes);
        });
    }

    public void registerPushToken(PushChannel channel, String token, String deviceId, String packageName, String userId, WebSocketSimpleCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.registerPushToken(channel,
                    token,
                    deviceId,
                    packageName,
                    userId,
                    mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "registerPushToken, channel is " + channel.getName() + ", token is " + token);
            sendWhenOpenInternal(bytes);
        });
    }

    public void clearHistoryMessage(Conversation conversation, long time, boolean forAllUsers, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            int scope = forAllUsers ? 1 : 0;
            byte[] bytes = mPbData.clearHistoryMessage(conversation, time, scope, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "clearHistoryMessage, conversation is " + conversation + ", time is " + time);
            sendWhenOpenInternal(bytes);
        });
    }

    public void deleteMessage(Conversation conversation, List<ConcreteMessage> msgList, boolean forAllUsers, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.deleteMessage(conversation, msgList, forAllUsers, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "deleteMessage, conversation is " + conversation);
            sendWhenOpenInternal(bytes);
        });
    }

    public void getUploadFileCred(String userId, UploadFileType fileType, String ext, QryUploadFileCredCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.getUploadFileCred(userId, fileType, ext, mCmdIndex++);
            JLogger.i("WS-Send", "getUploadFileCred, file type is " + fileType);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void setGlobalMute(boolean isMute, String userId, String timezone, List<TimePeriod> periods, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.setGlobalMute(isMute, userId, timezone, periods, mCmdIndex++);
            JLogger.i("WS-Send", "setGlobalMute, isMute is " + isMute);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void getGlobalMute(String userId, GetGlobalMuteCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.getGlobalMute(userId, mCmdIndex++);
            JLogger.i("WS-Send", "getGlobalMute");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void getFirstUnreadMessage(Conversation conversation, QryHisMsgCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.qryFirstUnreadMessage(conversation, mCmdIndex++);
            JLogger.i("WS-Send", "getFirstUnreadMessage");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void pushSwitch(boolean enablePush, String userId) {
        mSendHandler.post(() -> {
            byte[] bytes = mPbData.pushSwitch(enablePush, userId, mCmdIndex++);
            JLogger.i("WS-Send", "push switch, enable is " + enablePush);
            sendWhenOpenInternal(bytes);
        });
    }

    public void uploadLogStatus(int result, String userId, String messageId, String url) {
        mSendHandler.post(() -> {
            byte[] bytes = mPbData.uploadLogStatus(result, userId, messageId, url, mCmdIndex++);
            JLogger.i("WS-Send", "upload log status, result is " + result);
            sendWhenOpenInternal(bytes);
        });
    }

    public void joinChatroom(String chatroomId, boolean isAutoCreate, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.joinChatroom(chatroomId, isAutoCreate, mCmdIndex++);
            JLogger.i("WS-Send", "joinChatroom");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void quitChatroom(String chatroomId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.quitChatroom(chatroomId, mCmdIndex++);
            JLogger.i("WS-Send", "quitChatroom");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void setAttributes(String chatroomId, Map<String, String> attributes, UpdateChatroomAttrCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.setAttributes(chatroomId, attributes, mCmdIndex++);
            JLogger.i("WS-Send", "setAttributes");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void removeAttributes(String chatroomId, List<String> keys, UpdateChatroomAttrCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.removeAttributes(chatroomId, keys, mCmdIndex++);
            JLogger.i("WS-Send", "removeAttributes");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void syncChatroomMessages(String chatroomId, String userId, long syncTime, int prevMessageCount, QryHisMsgCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.syncChatroomMessages(chatroomId, userId, syncTime, prevMessageCount, mCmdIndex++);
            mWebSocketCommandManager.putCommand(key, callback);
            JLogger.i("WS-Send", "syncChatroomMessages, id is " + chatroomId + ", time is " + syncTime + ", count is " + prevMessageCount);
            sendWhenOpenInternal(bytes);
        });
    }

    public void syncChatroomAttributes(String chatroomId, String userId, long syncTime) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.syncChatroomAttributes(chatroomId, userId, syncTime, mCmdIndex++);
            JLogger.i("WS-Send", "syncChatroomAttributes");
            ChatroomWebSocketCallback callback = new ChatroomWebSocketCallback();
            callback.mChatroomId = chatroomId;
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void setLanguage(String language, String userId, WebSocketSimpleCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.setLanguage(language, userId, mCmdIndex++);
            JLogger.i("WS-Send", "set language: " + language);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void getLanguage(String userId, WebSocketDataCallback<String> callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.getLanguage(userId, mCmdIndex++);
            JLogger.i("WS-Send", "get language");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void addMessageReaction(String messageId, Conversation conversation, String reactionId, String userId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.addMsgSet(messageId, conversation, reactionId, userId, mCmdIndex++);
            JLogger.i("WS-Send", "add message reaction, messageId is " + messageId + ", reactionId is " + reactionId);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void removeMessageReaction(String messageId, Conversation conversation, String reactionId, String userId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.removeMsgSet(messageId, conversation, reactionId, userId, mCmdIndex++);
            JLogger.i("WS-Send", "remove message reaction, messageId is " + messageId + ", reactionId is " + reactionId);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void getMessagesReaction(List<String> messageIdList, Conversation conversation, MessageReactionListCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.queryMsgExSet(messageIdList, conversation, mCmdIndex++);
            JLogger.i("WS-Send", "get messages reaction, count is " + messageIdList.size());
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void createConversationTag(String tagId, String tagName, String userId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.createConversationTag(tagId, tagName, userId, mCmdIndex++);
            JLogger.i("WS-Send", "create conversation tag, tagId is " + tagId);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void destroyConversationTag(String tagId, String userId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.destroyConversationTag(tagId, userId, mCmdIndex++);
            JLogger.i("WS-Send", "destroy conversation tag, tagId is " + tagId);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void updateConversationTagName(String tagId, String name, String userId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.createConversationTag(tagId, name, userId, mCmdIndex++);
            JLogger.i("WS-Send", "update conversation tag name, tagId is " + tagId);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void getConversationTagList(String userId, WebSocketDataCallback<List<ConversationTagInfo>> callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.getConversationTagList(userId, mCmdIndex++);
            JLogger.i("WS-Send", "get conversation tag list");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void addConversationsToTag(List<Conversation> conversations, String tagId, String userId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.addConversationsToTag(conversations, tagId, userId, mCmdIndex++);
            JLogger.i("WS-Send", "add conversations to tag, tagId is " + tagId + ", count is " + conversations.size());
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void removeConversationsFromTag(List<Conversation> conversations, String tagId, String userId, WebSocketTimestampCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.removeConversationsFromTag(conversations, tagId, userId, mCmdIndex++);
            JLogger.i("WS-Send", "remove conversations from tag, tagId is " + tagId + ", count is " + conversations.size());
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void callInvite(String callId, boolean isMultiCall, CallConst.CallMediaType mediaType, Conversation conversation, List<String> userIdList, int engineType, String extra, CallAuthCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.callInvite(callId, isMultiCall, mediaType, conversation, userIdList, engineType, extra, mCmdIndex++);
            JLogger.i("WS-Send", "call invite, callId is " + callId + ", isMultiCall is " + isMultiCall);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void callHangup(String callId, WebSocketSimpleCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.callHangup(callId, mCmdIndex++);
            JLogger.i("WS-Send", "call hangup, callId is " + callId);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void callAccept(String callId, CallAuthCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.callAccept(callId, mCmdIndex++);
            JLogger.i("WS-Send", "call accept, callId is " + callId);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void callConnected(String callId, WebSocketSimpleCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.callConnected(callId, mCmdIndex++);
            JLogger.i("WS-Send", "call connected, callId is " + callId);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void callJoin(String callId, RtcRoomListCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.callJoin(callId, mCmdIndex++);
            JLogger.i("WS-Send", "call join, callId is " + callId);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void getConversationCallInfo(Conversation conversation, String userId, WebSocketDataCallback<CallInfo> callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.getConversationCallInfo(conversation, userId, mCmdIndex++);
            JLogger.i("WS-Send", "get conversation call info");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void queryCallRooms(String userId, RtcRoomListCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.queryCallRooms(userId, mCmdIndex++);
            JLogger.i("WS-Send", "query call rooms");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void queryCallRoom(String roomId, RtcRoomListCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.queryCallRoom(roomId, mCmdIndex++);
            JLogger.i("WS-Send", "query call room");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void fetchUserInfo(String userId, WebSocketDataCallback<UserInfo> callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.fetchUserInfo(userId, mCmdIndex++);
            JLogger.i("WS-Send", "fetch user info, userId is " + userId);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void fetchGroupInfo(String groupId, WebSocketDataCallback<GroupInfo> callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.fetchGroupInfo(groupId, mCmdIndex++);
            JLogger.i("WS-Send", "fetch group info, groupId is " + groupId);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void fetchFriendInfo(String userId, String currentUserId, WebSocketDataCallback<FriendInfo> callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.fetchFriendInfo(userId, currentUserId, mCmdIndex++);
            JLogger.i("WS-Send", "fetch friend info, userId is " + userId);
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void getUserStatus(List<String> userIdList, String currentUserId, WebSocketDataCallback<List<UserStatus>> callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.getUserStatus(userIdList, currentUserId, mCmdIndex++);
            JLogger.i("WS-Send", "get user status, count is " + userIdList.size());
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void getPubKeys(String userId, String currentUserId, WebSocketDataCallback<List<E2EEInfo>> callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.getPubKeys(userId, currentUserId, mCmdIndex++);
            JLogger.i("WS-Send", "get pub keys");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void uploadPubKey(byte[] pubKey, String deviceId, String currentUserId, WebSocketSimpleCallback callback) {
        mSendHandler.post(() -> {
            Integer key = mCmdIndex;
            byte[] bytes = mPbData.uploadPubKey(pubKey, deviceId, currentUserId, mCmdIndex++);
            JLogger.i("WS-Send", "upload pub key");
            mWebSocketCommandManager.putCommand(key, callback);
            sendWhenOpenInternal(bytes);
        });
    }

    public void rtcPing(String callId) {
        mSendHandler.post(() -> {
            JLogger.v("WS-Send", "rtc ping");
            byte[] bytes = mPbData.rtcPingData(callId, mCmdIndex++);
            sendWhenOpenInternal(bytes);
        });
    }

    public void startHeartbeat() {
        mHeartbeatManager.start(false);
    }

    public void stopHeartbeat() {
        mHeartbeatManager.stop();
    }

    public void handleHeartbeatTimeout() {
        if (mConnectListener != null) {
            mConnectListener.onTimeOut();
        }
    }

    public synchronized void pushRemainCmdAndCallbackError() {
        ArrayList<IWebSocketCallback> errorList = mWebSocketCommandManager.clearCommand();
        for (int i = 0; i < errorList.size(); i++) {
            onCommandError(errorList.get(i), JErrorCode.CONNECTION_UNAVAILABLE);
        }
    }

    public void reset() {
        mSendHandler.post(this::resetWebSocketClient);
    }

    public void ping() {
        mSendHandler.post(() -> {
            JLogger.v("WS-Send", "ping");
            byte[] bytes = mPbData.pingData();
            sendWhenOpenInternal(bytes);
        });
    }

    @Override
    public void onCommandTimeOut(IWebSocketCallback callback) {
        onCommandError(callback, JErrorCode.OPERATION_TIMEOUT);
    }

    @Override
    public void onTimeoutCountExceed() {
        if (mConnectListener != null) {
            mConnectListener.onTimeOut();
        }
    }

    private void onCommandError(IWebSocketCallback callback, int errorCode) {
        if (callback == null) return;
        if (callback instanceof SendMessageCallback) {
            SendMessageCallback sCallback = (SendMessageCallback) callback;
            sCallback.onError(errorCode, sCallback.getClientMsgNo());
        } else if (callback instanceof QryHisMsgCallback) {
            QryHisMsgCallback sCallback = (QryHisMsgCallback) callback;
            sCallback.onError(errorCode);
        } else if (callback instanceof SyncConversationsCallback) {
            SyncConversationsCallback sCallback = (SyncConversationsCallback) callback;
            sCallback.onError(errorCode);
        } else if (callback instanceof WebSocketSimpleCallback) {
            WebSocketSimpleCallback sCallback = (WebSocketSimpleCallback) callback;
            sCallback.onError(errorCode);
        } else if (callback instanceof WebSocketTimestampCallback) {
            WebSocketTimestampCallback sCallback = (WebSocketTimestampCallback) callback;
            sCallback.onError(errorCode);
        } else if (callback instanceof QryUploadFileCredCallback) {
            QryUploadFileCredCallback sCallback = (QryUploadFileCredCallback) callback;
            sCallback.onError(errorCode);
        } else if (callback instanceof AddConversationCallback) {
            AddConversationCallback sCallback = (AddConversationCallback) callback;
            sCallback.onError(errorCode);
        } else if (callback instanceof GetGlobalMuteCallback) {
            GetGlobalMuteCallback sCallback = (GetGlobalMuteCallback) callback;
            sCallback.onError(errorCode);
        } else if (callback instanceof UpdateChatroomAttrCallback) {
            UpdateChatroomAttrCallback sCallback = (UpdateChatroomAttrCallback) callback;
            sCallback.onComplete(errorCode, null);
        } else if (callback instanceof CallAuthCallback) {
            CallAuthCallback sCallback = (CallAuthCallback) callback;
            sCallback.onError(errorCode);
        } else if (callback instanceof RtcRoomListCallback) {
            RtcRoomListCallback sCallback = (RtcRoomListCallback) callback;
            sCallback.onError(errorCode);
        } else if (callback instanceof MessageReactionListCallback) {
            MessageReactionListCallback sCallback = (MessageReactionListCallback) callback;
            sCallback.onError(errorCode);
        } else if (callback instanceof WebSocketDataCallback) {
            WebSocketDataCallback sCallback = (WebSocketDataCallback) callback;
            sCallback.onError(errorCode);
        } else if (callback instanceof GetTopMsgCallback) {
            GetTopMsgCallback sCallback = (GetTopMsgCallback) callback;
            sCallback.onError(errorCode);
        } else if (callback instanceof GetFavoriteMsgCallback) {
            GetFavoriteMsgCallback sCallback = (GetFavoriteMsgCallback) callback;
            sCallback.onError(errorCode);
        }
    }

    public interface IWebSocketConnectListener {
        void onConnectComplete(int errorCode, String userId, String session, boolean enableE2EE, int mentionClearType, String extra);

        void onDisconnect(int errorCode, String extra);

        void onWebSocketFail();

        void onWebSocketClose();

        void onTimeOut();
    }

    public interface IWebSocketMessageListener {
        boolean onMessageReceive(ConcreteMessage message);
        void onSyncNotify(long syncTime);
        void onChatroomSyncNotify(String chatroomId, long syncTime);
        void onMessageSend(String messageId, long timestamp, long seqNo, String clientUid, String contentType, MessageContent content, int count);
    }

    public interface IWebSocketChatroomListener {
        void onSyncChatroomAttrNotify(String chatroomId, long syncTime);
        void onAttributesSync(String chatroomId, List<ChatroomAttributeItem> items, int code);
        void onChatroomDestroy(String chatroomId);
        void onChatroomQuit(String chatroomId);
        void onChatroomKick(String chatroomId);
    }

    public interface IWebSocketCallListener {
        void onCallInvite(RtcRoom room, UserInfo inviter, List<UserInfo> targetUsers);
        // User hung up actively
        void onCallHangup(RtcRoom room, UserInfo user);
        // User went offline or was kicked out of the call
        void onCallQuit(RtcRoom room, List<CallMember> members);
        void onCallAccept(RtcRoom room, UserInfo user);
        void onRoomDestroy(RtcRoom room);
        void onUserJoin(List<CallMember> users, RtcRoom room);
    }

    @Override
    public void onOpen(JWebSocketClient client, ServerHandshake handshakedata) {
        mSendHandler.post(() -> {
            if (mIsCompeteFinish) {
                client.close();
                return;
            }
            for (int i = 0; i < mCompeteWSCList.size(); i++) {
                JWebSocketClient wsc = mCompeteWSCList.get(i);
                if (wsc == client) {
                    JLogger.i("WS-Connect", "onOpen");
                    mIsCompeteFinish = true;
                    mCompeteStatusList.set(i, WebSocketStatus.SUCCESS);
                    mWebSocketClient = client;
                    sendConnectMsg();
                    break;
                }
            }
        });
    }

    @Override
    public void onMessage(JWebSocketClient client, String message) {
        if (client != mWebSocketClient) {
            return;
        }
        mHeartbeatManager.updateLastMessageReceivedTime();
    }

    @Override
    public void onMessage(JWebSocketClient client, ByteBuffer bytes) {
        if (client != mWebSocketClient) {
            return;
        }
        mHeartbeatManager.updateLastMessageReceivedTime();
        PBRcvObj obj = mPbData.rcvObjWithBytes(bytes);
        if (obj.timestamp > 0) {
            mTimeDifference = obj.timestamp - System.currentTimeMillis();
        }
        switch (obj.getRcvType()) {
            case PBRcvObj.PBRcvType.connectAck:
                handleConnectAckMsg(obj.mConnectAck);
                break;
            case PBRcvObj.PBRcvType.publishMsgAck:
                handlePublishAckMsg(obj.mPublishMsgAck);
                break;
            case PBRcvObj.PBRcvType.qryHisMessagesAck:
                handleQryHisMsgAck(obj.mQryHisMsgAck);
                break;
            case PBRcvObj.PBRcvType.syncConversationsAck:
                handleSyncConversationAck(obj.mSyncConvAck);
                break;
            case PBRcvObj.PBRcvType.publishMsg:
                handleReceiveMessage(obj.mPublishMsgBody);
                break;
            case PBRcvObj.PBRcvType.publishMsgNtf:
                handlePublishMsgNtf(obj.mPublishMsgNtf);
                break;
            case PBRcvObj.PBRcvType.syncMessagesAck:
                handleSyncMsgAck(obj.mQryHisMsgAck);
                break;
            case PBRcvObj.PBRcvType.pong:
                handlePong();
                break;
            case PBRcvObj.PBRcvType.disconnectMsg:
                handleDisconnectMsg(obj.mDisconnectMsg);
                break;
            case PBRcvObj.PBRcvType.qryReadDetailAck:
                handleQryReadDetailAck(obj.mTemplateAck);
                break;
            case PBRcvObj.PBRcvType.simpleQryAck:
                handleSimpleQryAck(obj.mSimpleQryAck);
                break;
            case PBRcvObj.PBRcvType.simpleQryAckCallbackTimestamp:
                handleSimpleQryAckWithTimeCallback(obj.mSimpleQryAck);
                break;
            case PBRcvObj.PBRcvType.qryFileCredAck:
                handleUploadFileCredCallback(obj.mQryFileCredAck);
                break;
            case PBRcvObj.PBRcvType.addConversationAck:
                handleAddConversationAck(obj.mConversationInfoAck);
                break;
            case PBRcvObj.PBRcvType.globalMuteAck:
                handleGlobalMuteAck(obj.mGlobalMuteAck);
                break;
            case PBRcvObj.PBRcvType.qryFirstUnreadMsgAck:
                handleFirstUnreadMsgAck(obj.mQryHisMsgAck);
                break;
            case PBRcvObj.PBRcvType.publishChatroomMsgNtf:
                handlePublishChatroomMsgNtf(obj.mPublishMsgNtf);
                break;
            case PBRcvObj.PBRcvType.publishChatroomAttrNtf:
                handlePublishChatroomAttrNtf(obj.mPublishMsgNtf);
                break;
            case PBRcvObj.PBRcvType.syncChatroomMsgAck:
                handleSyncChatroomMsgAck(obj.mQryHisMsgAck);
                break;
            case PBRcvObj.PBRcvType.setChatroomAttrAck:
            case PBRcvObj.PBRcvType.removeChatroomAttrAck:
                handleChatroomAttrAck(obj.mChatroomAttrsAck);
                break;
            case PBRcvObj.PBRcvType.syncChatroomAttrsAck:
                handleSyncChatroomAttrAck(obj.mChatroomAttrsAck);
                break;
            case PBRcvObj.PBRcvType.chatroomDestroyNtf:
                handleChatroomDestroyNtf(obj.mPublishMsgNtf);
                break;
            case PBRcvObj.PBRcvType.chatroomEventNtf:
                handleChatroomEventNtf(obj.mPublishMsgNtf);
                break;
            case PBRcvObj.PBRcvType.rtcRoomEventNtf:
                handleRtcRoomEventNtf(obj.mRtcRoomEventNtf);
                break;
            case PBRcvObj.PBRcvType.rtcInviteEventNtf:
                handleRtcInviteEventNtf(obj.mRtcInviteEventNtf);
                break;
            case PBRcvObj.PBRcvType.callAuthAck:
                handleRtcInviteAck(obj.mRtcAuthAck);
                break;
            case PBRcvObj.PBRcvType.qryCallRoomsAck:
                handleRtcQryCallRoomsAck(obj.mRtcQryCallRoomsAck);
                break;
            case PBRcvObj.PBRcvType.qryCallRoomAck:
                //Reuse mRtcQryCallRoomsAck
                handleRtcQryCallRoomsAck(obj.mRtcQryCallRoomsAck);
                break;
            case PBRcvObj.PBRcvType.getUserSettingAck:
                handleGetUserSettingAck(obj.mStringAck);
                break;
            case PBRcvObj.PBRcvType.qryMsgExtAck:
                handleQryMsgExtAck(obj.mQryMsgExtAck);
                break;
            case PBRcvObj.PBRcvType.getTopMsgAck:
                handleGetTopMsgAck(obj.mGetTopMsgAck);
                break;
            case PBRcvObj.PBRcvType.getFavoriteMsgAck:
                handleGetFavoriteMsgAck(obj.mGetFavoriteMsgAck);
                break;
            case PBRcvObj.PBRcvType.getConversationConfAck:
                //noinspection unchecked
                handleGetConversationConfAck(obj.mTemplateAck);
                break;
            case PBRcvObj.PBRcvType.getUserInfoAck:
                //noinspection unchecked
                handleGetUserInfoAck(obj.mTemplateAck);
                break;
            case PBRcvObj.PBRcvType.getGroupInfoAck:
                //noinspection unchecked
                handleGetGroupInfoAck(obj.mTemplateAck);
                break;
            case PBRcvObj.PBRcvType.getFriendInfosAck:
                //noinspection unchecked
                handleGetFriendInfoAck(obj.mTemplateAck);
                break;
            case PBRcvObj.PBRcvType.getConversationTagListAck:
                //noinspection unchecked
                handleGetConversationTagListAck(obj.mTemplateAck);
                break;
            case PBRcvObj.PBRcvType.getUserStatusAck:
            case PBRcvObj.PBRcvType.qryPubKeysAck:
                handleTemplateAck(obj.mTemplateAck);
                break;
            default:
                JLogger.i("WS-Receive", "default, type is " + obj.getRcvType());
                break;
        }
    }

    @Override
    public void onClose(JWebSocketClient client, int code, String reason, boolean remote) {
        mSendHandler.post(() -> {
            if (mIsCompeteFinish) {
                if (client != mWebSocketClient) {
                    return;
                }
                JLogger.i("WS-Connect", "onClose isCompeteFinish, code is " + code + ", reason is " + reason + ", isRemote is " + remote + ", clientIP is " + JUtility.getLocalIPv4Address()  + ", osVersion is " + Build.VERSION.RELEASE + ", networkId is " + mNetworkType + ", carrier is " + mCarrier + ", sdkVersion is " + SDK_VERSION);
                resetWebSocketClient();
                if (reason.contains("403")) {
                    JLogger.e("WS-Connect", "webSocket 403");
                    if (mConnectListener != null) {
                        mConnectListener.onConnectComplete(ConstInternal.ErrorCode.CONNECT_FORBIDDEN, "", "", false, -1, "");
                    }
                } else {
                    if (remote && mConnectListener != null) {
                        mConnectListener.onWebSocketClose();
                    }
                }
            } else {
                for (int i = 0; i < mCompeteWSCList.size(); i++) {
                    JWebSocketClient wsc = mCompeteWSCList.get(i);
                    if (wsc == client) {
                        mCompeteStatusList.set(i, WebSocketStatus.FAILURE);
                        break;
                    }
                }
                boolean allFailed = true;
                for (WebSocketStatus status : mCompeteStatusList) {
                    if (WebSocketStatus.FAILURE != status) {
                        allFailed = false;
                        break;
                    }
                }
                if (allFailed) {
                    JLogger.i("WS-Connect", "onClose, code is " + code + ", reason is " + reason + ", isRemote " + remote + ", clientIP is " + JUtility.getLocalIPv4Address()  + ", osVersion is " + Build.VERSION.RELEASE + ", networkId is " + mNetworkType + ", carrier is " + mCarrier + ", sdkVersion is " + SDK_VERSION);
                    resetWebSocketClient();
                    if (reason.contains("403")) {
                        JLogger.e("WS-Connect", "webSocket 403");
                        if (mConnectListener != null) {
                            mConnectListener.onConnectComplete(ConstInternal.ErrorCode.CONNECT_FORBIDDEN, "", "", false, -1, "");
                        }
                    } else {
                        if (mConnectListener != null) {
                            mConnectListener.onWebSocketClose();
                        }
                    }
                }
            }
        });
    }

    @Override
    public void onError(JWebSocketClient client, Exception ex) {
        if (client != mWebSocketClient) {
            return;
        }
        ex.printStackTrace();
        JLogger.e("WS-Connect", "onError, msg is " + ex.getMessage());
        //Do not handle it to avoid reconnecting because of business-layer exceptions
//        mSendHandler.post(this::resetWebSocketClient);
//        if (mConnectListener != null) {
//            mConnectListener.onWebSocketFail();
//        }
    }

    public void setToken(String token) {
        mToken = token;
    }

    public void setAppKey(String appKey) {
        mAppKey = appKey;
    }

    public long getTimeDifference() {
        return mTimeDifference;
    }

    private void sendConnectMsg() {
        mPbData.resetDataConverter();
        String ip = JUtility.getLocalIPv4Address();
        byte[] bytes = mPbData.connectData(mAppKey,
                mToken,
                mDeviceId,
                ConstInternal.PLATFORM,
                Build.BRAND,
                Build.MODEL,
                Build.VERSION.RELEASE,
                mPackageName,
                mPushChannel,
                mPushToken,
                mNetworkType,
                mCarrier,
                ip == null ? "" : ip,
                mLanguage,
                mNoKick);
        sendWhenOpenInternal(bytes);
    }

    private void sendDisconnectMsg(boolean receivePush) {
        byte[] bytes = mPbData.disconnectData(receivePush);
        sendWhenOpenInternal(bytes);
        mSendHandler.post(this::resetWebSocketClient);
    }

    private void sendPublishAck(int index) {
        JLogger.v("WS-Send", "publish ack");
        byte[] bytes = mPbData.publishAckData(index);
        sendWhenOpenInternal(bytes);
    }

    private void handleConnectAckMsg(@NonNull PBRcvObj.ConnectAck ack) {
        JLogger.i("WS-Receive", "handleConnectAckMsg, connect userId is " + ack.userId);
        if (mConnectListener != null) {
            mConnectListener.onConnectComplete(ack.code, ack.userId, ack.session, ack.enableE2EE, ack.mentionClearType, ack.extra);
        }
    }

    private void handlePublishAckMsg(PBRcvObj.PublishMsgAck ack) {
        JLogger.i("WS-Receive", "handlePublishAckMsg, msgId is " + ack.msgId + ", code is " + ack.code);
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) {
            if (ack.code == 0) {
                mMessageListener.onMessageSend(ack.msgId, ack.timestamp, ack.seqNo, ack.clientUid, ack.contentType, ack.content, ack.groupMemberCount);
            }
            return;
        }
        if (c instanceof SendMessageCallback) {
            SendMessageCallback callback = (SendMessageCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code, callback.getClientMsgNo());
            } else {
                callback.onSuccess(callback.getClientMsgNo(), ack.msgId, ack.timestamp, ack.seqNo, ack.contentType, ack.content, ack.groupMemberCount);
            }
        }
    }

    private void handleQryHisMsgAck(PBRcvObj.QryHisMsgAck ack) {
        JLogger.i("WS-Receive", "handleQryHisMsgAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof QryHisMsgCallback) {
            QryHisMsgCallback callback = (QryHisMsgCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.msgList, ack.isFinished);
            }
        }
    }

    private void handleSyncConversationAck(PBRcvObj.SyncConvAck ack) {
        JLogger.i("WS-Receive", "handleSyncConversationAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof SyncConversationsCallback) {
            SyncConversationsCallback callback = (SyncConversationsCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.convList, ack.deletedConvList, ack.isFinished);
            }
        }
    }

    private void handleSyncMsgAck(PBRcvObj.QryHisMsgAck ack) {
        JLogger.i("WS-Receive", "handleSyncMsgAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof QryHisMsgCallback) {
            QryHisMsgCallback callback = (QryHisMsgCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.msgList, ack.isFinished);
            }
        }
    }

    private void handleSyncChatroomMsgAck(PBRcvObj.QryHisMsgAck ack) {
        JLogger.i("WS-Receive", "handleSyncChatroomMsgAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof QryHisMsgCallback) {
            QryHisMsgCallback callback = (QryHisMsgCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.msgList, ack.isFinished);
            }
        }
    }

    private void handlePublishChatroomMsgNtf(PBRcvObj.PublishMsgNtf ntf) {
        JLogger.i("WS-Receive", "handlePublishChatroomMsgNtf");
        if (mMessageListener != null) {
            mMessageListener.onChatroomSyncNotify(ntf.chatroomId, ntf.syncTime);
        }
    }

    private void handlePublishChatroomAttrNtf(PBRcvObj.PublishMsgNtf ntf) {
        JLogger.i("WS-Receive", "handlePublishChatroomAttrNtf");
        if (mChatroomListener != null) {
            mChatroomListener.onSyncChatroomAttrNotify(ntf.chatroomId, ntf.syncTime);
        }
    }

    private void handleChatroomAttrAck(PBRcvObj.ChatroomAttrsAck ack) {
        JLogger.i("WS-Receive", "handleChatroomAttrAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof UpdateChatroomAttrCallback) {
            UpdateChatroomAttrCallback callback = (UpdateChatroomAttrCallback) c;
            callback.onComplete(ack.code, ack.items);
        }
    }

    private void handleSyncChatroomAttrAck(PBRcvObj.ChatroomAttrsAck ack) {
        JLogger.i("WS-Receive", "handleSyncChatroomAttrAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof ChatroomWebSocketCallback) {
            ChatroomWebSocketCallback callback = (ChatroomWebSocketCallback) c;
            if (mChatroomListener != null) {
                mChatroomListener.onAttributesSync(callback.mChatroomId, ack.items, ack.code);
            }
        }
    }

    private void handleChatroomDestroyNtf(PBRcvObj.PublishMsgNtf ntf) {
        JLogger.i("WS-Receive", "handleChatroomDestroyNtf");
        if (mChatroomListener != null) {
            mChatroomListener.onChatroomDestroy(ntf.chatroomId);
        }
    }

    private void handleChatroomEventNtf(PBRcvObj.PublishMsgNtf ntf) {
        JLogger.i("WS-Receive", "handleChatroomEventNtf");
        if (ntf.type == PBRcvObj.PBChatroomEventType.QUIT
        || ntf.type == PBRcvObj.PBChatroomEventType.FALLOUT) {
            if (mChatroomListener != null) {
                mChatroomListener.onChatroomQuit(ntf.chatroomId);
            }
        } else if (ntf.type == PBRcvObj.PBChatroomEventType.KICK) {
            if (mChatroomListener != null) {
                mChatroomListener.onChatroomKick(ntf.chatroomId);
            }
        }
    }

    private void handleRtcRoomEventNtf(PBRcvObj.RtcRoomEventNtf ntf) {
        JLogger.i("Call-RmEvent", "type is " + ntf.eventType);
        switch (ntf.eventType) {
            case QUIT:
                if (mCallListener != null) {
                    mCallListener.onCallQuit(ntf.room, ntf.members);
                }
                break;

            case DESTROY:
                if (mCallListener != null) {
                    mCallListener.onRoomDestroy(ntf.room);
                }
                break;

            case JOIN:
                if (mCallListener != null) {
                    mCallListener.onUserJoin(ntf.members, ntf.room);
                }
                break;

            //todo

            default:
                break;
        }
    }

    private void handleRtcInviteEventNtf(PBRcvObj.RtcInviteEventNtf ntf) {
        JLogger.i("WS-Receive", "handleRtcInviteEventNtf");
        switch (ntf.type) {
            case INVITE:
                if (mCallListener != null) {
                    mCallListener.onCallInvite(ntf.room, ntf.user, ntf.targetUsers);
                }
                break;

            case HANGUP:
                if (mCallListener != null) {
                    mCallListener.onCallHangup(ntf.room, ntf.user);
                }
                break;

            case ACCEPT:
                if (mCallListener != null) {
                    mCallListener.onCallAccept(ntf.room, ntf.user);
                }
                break;

            default:
                break;
        }
    }

    private void handleRtcInviteAck(PBRcvObj.RtcAuthAck ack) {
        JLogger.i("WS-Receive", "handleRtcInviteAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) {
            return;
        }
        if (c instanceof CallAuthCallback) {
            CallAuthCallback callback = (CallAuthCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.token, ack.url);
            }
        }
    }

    private void handleRtcQryCallRoomsAck(PBRcvObj.RtcQryCallRoomsAck ack) {
        JLogger.i("WS-Receive", "handleRtcQryCallRoomsAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) {
            return;
        }
        if (c instanceof RtcRoomListCallback) {
            RtcRoomListCallback callback = (RtcRoomListCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.rooms);
            }
        }
    }

    private void handleGetUserSettingAck(PBRcvObj.StringAck ack) {
        JLogger.i("WS-Receive", "handleGetUserInfoAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) {
            return;
        }
        if (c instanceof WebSocketDataCallback) {
            @SuppressWarnings("unchecked")
            WebSocketDataCallback<String> callback = (WebSocketDataCallback<String>) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.str);
            }
        }
    }

    private void handleQryMsgExtAck(PBRcvObj.QryMsgExtAck ack) {
        JLogger.i("WS-Receive", "handleQryMsgExtAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) {
            return;
        }
        if (c instanceof MessageReactionListCallback) {
            MessageReactionListCallback callback = (MessageReactionListCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.reactionList);
            }
        }
    }

    private void handleGetTopMsgAck(PBRcvObj.GetTopMsgAck ack) {
        JLogger.i("WS-Receive", "handleGetTopMsgAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) {
            return;
        }
        if (c instanceof GetTopMsgCallback) {
            GetTopMsgCallback callback = (GetTopMsgCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.message, ack.userInfo, ack.createdTime);
            }
        }
    }

    private void handleGetFavoriteMsgAck(PBRcvObj.GetFavoriteMsgAck ack) {
        JLogger.i("WS-Receive", "handleGetFavoriteMsgAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) {
            return;
        }
        if (c instanceof GetFavoriteMsgCallback) {
            GetFavoriteMsgCallback callback = (GetFavoriteMsgCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.favoriteMessages, ack.offset);
            }
        }
    }

    private void handleGetConversationConfAck(PBRcvObj.TemplateAck<CallInfo> ack) {
        JLogger.i("WS-Receive", "handleGetConversationConfAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) {
            return;
        }
        if (c instanceof WebSocketDataCallback) {
            @SuppressWarnings("unchecked")
            WebSocketDataCallback<CallInfo> callback = (WebSocketDataCallback<CallInfo>) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.t);
            }
        }
    }

    private void handleGetUserInfoAck(PBRcvObj.TemplateAck<UserInfo> ack) {
        JLogger.i("WS-Receive", "handleGetUserInfoAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) {
            return;
        }
        if (c instanceof WebSocketDataCallback) {
            @SuppressWarnings("unchecked")
            WebSocketDataCallback<UserInfo> callback = (WebSocketDataCallback<UserInfo>) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.t);
            }
        }
    }

    private void handleGetGroupInfoAck(PBRcvObj.TemplateAck<GroupInfo> ack) {
        JLogger.i("WS-Receive", "handleGetGroupInfoAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) {
            return;
        }
        if (c instanceof WebSocketDataCallback) {
            @SuppressWarnings("unchecked")
            WebSocketDataCallback<GroupInfo> callback = (WebSocketDataCallback<GroupInfo>) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.t);
            }
        }
    }

    private void handleGetFriendInfoAck(PBRcvObj.TemplateAck<FriendInfo> ack) {
        JLogger.i("WS-Receive", "handleGetFriendInfoAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) {
            return;
        }
        if (c instanceof WebSocketDataCallback) {
            @SuppressWarnings("unchecked")
            WebSocketDataCallback<FriendInfo> callback = (WebSocketDataCallback<FriendInfo>) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.t);
            }
        }
    }

    private void handleGetConversationTagListAck(PBRcvObj.TemplateAck<List<ConversationTagInfo>> ack) {
        JLogger.i("WS-Receive", "handleGetConversationTagListAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) {
            return;
        }
        if (c instanceof WebSocketDataCallback) {
            @SuppressWarnings("unchecked")
            WebSocketDataCallback<List<ConversationTagInfo>> callback = (WebSocketDataCallback<List<ConversationTagInfo>>) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.t);
            }
        }
    }

    private void handleTemplateAck(PBRcvObj.TemplateAck ack) {
        JLogger.i("WS-Receive", "handleTemplateAck");
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof WebSocketDataCallback) {
            WebSocketDataCallback callback = (WebSocketDataCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.t);
            }
        }
    }

    private void handleReceiveMessage(PBRcvObj.PublishMsgBody body) {
        JLogger.i("WS-Receive", "handleReceiveMessage");
        boolean needAck = false;
        if (mMessageListener != null) {
            needAck = mMessageListener.onMessageReceive(body.rcvMessage);
        }
        if (body.qos == 1 && needAck) {
            mSendHandler.post(() -> sendPublishAck(body.index));
        }
    }

    private void handlePublishMsgNtf(PBRcvObj.PublishMsgNtf ntf) {
        JLogger.i("WS-Receive", "handlePublishMsgNtf");
        if (mMessageListener != null) {
            mMessageListener.onSyncNotify(ntf.syncTime);
        }
    }

    private void handlePong() {
        JLogger.v("WS-Receive", "handlePong");
    }

    private void handleDisconnectMsg(PBRcvObj.DisconnectMsg msg) {
        JLogger.i("WS-Receive", "handleDisconnectMsg");
        mSendHandler.post(this::resetWebSocketClient);
        if (mConnectListener != null) {
            mConnectListener.onDisconnect(msg.code, msg.extra);
        }
    }

    private void handleSimpleQryAck(PBRcvObj.SimpleQryAck ack) {
        JLogger.i("WS-Receive", "handleSimpleQryAck, code is " + ack.code);
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof WebSocketSimpleCallback) {
            WebSocketSimpleCallback callback = (WebSocketSimpleCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess();
            }
        }
    }

    private void handleSimpleQryAckWithTimeCallback(PBRcvObj.SimpleQryAck ack) {
        JLogger.i("WS-Receive", "handleSimpleQryAckWithTimeCallback, code is " + ack.code);
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof WebSocketTimestampCallback) {
            WebSocketTimestampCallback callback = (WebSocketTimestampCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.timestamp);
            }
        }
    }

    private void handleTimestampCallback(PBRcvObj.TimestampQryAck ack) {
        JLogger.i("WS-Receive", "handleTimestampAck, code is " + ack.code);
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof WebSocketTimestampCallback) {
            WebSocketTimestampCallback callback = (WebSocketTimestampCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.operationTime);
            }
        }
    }

    private void handleQryReadDetailAck(PBRcvObj.TemplateAck<GroupMessageReadInfoDetail> ack) {
        JLogger.i("WS-Receive", "handleQryReadDetailAck, code is " + ack.code);
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof WebSocketDataCallback) {
            WebSocketDataCallback<GroupMessageReadInfoDetail> callback = (WebSocketDataCallback<GroupMessageReadInfoDetail>) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.t);
            }
        }
    }

    private void handleUploadFileCredCallback(PBRcvObj.QryFileCredAck ack) {
        JLogger.i("WS-Receive", "handleUploadFileCredCallback, code is " + ack.code);
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof QryUploadFileCredCallback) {
            QryUploadFileCredCallback callback = (QryUploadFileCredCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.ossType, ack.qiNiuCred, ack.preSignCred);
            }
        }
    }

    private void handleAddConversationAck(PBRcvObj.ConversationInfoAck ack) {
        JLogger.i("WS-Receive", "handleAddConversationAck, code is " + ack.code);
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof AddConversationCallback) {
            AddConversationCallback callback = (AddConversationCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.timestamp, ack.conversationInfo);
            }
        }
    }

    private void handleGlobalMuteAck(PBRcvObj.GlobalMuteAck ack) {
        JLogger.i("WS-Receive", "handleGlobalMuteAck, code is " + ack.code);
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof GetGlobalMuteCallback) {
            GetGlobalMuteCallback callback = (GetGlobalMuteCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.isMute, ack.timezone, ack.periods);
            }
        }
    }

    private void handleFirstUnreadMsgAck(PBRcvObj.QryHisMsgAck ack) {
        JLogger.i("WS-Receive", "handleFirstUnreadMsgAck, code is " + ack.code);
        IWebSocketCallback c = mWebSocketCommandManager.removeCommand(ack.index);
        if (c == null) return;
        if (c instanceof QryHisMsgCallback) {
            QryHisMsgCallback callback = (QryHisMsgCallback) c;
            if (ack.code != 0) {
                callback.onError(ack.code);
            } else {
                callback.onSuccess(ack.msgList, ack.isFinished);
            }
        }
    }

    private void sendWhenOpenInternal(byte[] bytes) {
        if (mWebSocketClient != null && mWebSocketClient.isOpen()) {
            try {
                mWebSocketClient.send(bytes);
            } catch (WebsocketNotConnectedException e) {
                e.printStackTrace();
                webSocketSendFail();
            }
            return;
        }
        JLogger.e("WS-Send", mWebSocketClient == null ? "mWebSocketClient is null" : "mWebSocketClient is not open");
        //The connection may not have succeeded yet, or may not be connected at all
        //webSocketSendFail();
        pushRemainCmdAndCallbackError();
    }

    private void webSocketSendFail() {
        pushRemainCmdAndCallbackError();
        mConnectListener.onWebSocketClose();
    }

    private void resetWebSocketClient() {
        mWebSocketClient = null;
        mCompeteWSCList.clear();
        mCompeteStatusList.clear();
        mIsCompeteFinish = false;
    }
    
    private void addConnectHeader(JWebSocketClient c) {
        if (mConnectHeaders != null && !mConnectHeaders.isEmpty()) {
            for (Map.Entry<String, String> entry : mConnectHeaders.entrySet()) {
                c.addHeader(entry.getKey(), entry.getValue());
            }
        }
        c.addHeader("x-appkey", mAppKey);
        c.addHeader("x-token", mToken);
        c.addHeader("x-platform", ConstInternal.PLATFORM);
        c.addHeader("x-version", SDK_VERSION);
        c.addHeader("x-device", Build.BRAND + "-" + Build.MODEL);
        c.addHeader("x-device_id", mDeviceId);

        Random random = new Random();
        int randomNum = random.nextInt(100000);
        @SuppressLint("DefaultLocale") String nonce = String.format("%05d", randomNum);
        String timestamp = String.valueOf(System.currentTimeMillis());
        String signature = JUtility.createSignature(nonce, timestamp, mSignKey);
        c.addHeader("X-Nonce", nonce);
        c.addHeader("X-Timestamp", timestamp);
        c.addHeader("X-Signature", signature);
    }

    private URI createWebSocketUri(String server) {
        String webSocketUrl;
        if (server.contains(PROTOCOL_HEAD)) {
            webSocketUrl = server + WEB_SOCKET_SUFFIX;
        } else {
            webSocketUrl = WS_HEAD_PREFIX + server + WEB_SOCKET_SUFFIX;
        }
        return URI.create(webSocketUrl);
    }

    private enum WebSocketStatus {IDLE, FAILURE, SUCCESS}

    private String mAppKey;
    private String mToken;
    private String mDeviceId;
    private String mPackageName;
    private String mNetworkType;
    private String mCarrier;
    private PushChannel mPushChannel;
    private String mPushToken;
    private String mLanguage;
    private final PBData mPbData;
    private final WebSocketCommandManager mWebSocketCommandManager;
    private final HeartbeatManager mHeartbeatManager;
    private IWebSocketConnectListener mConnectListener;
    private IWebSocketMessageListener mMessageListener;
    private IWebSocketChatroomListener mChatroomListener;
    private IWebSocketCallListener mCallListener;
    private Integer mCmdIndex = 0;
    private JWebSocketClient mWebSocketClient;
    private boolean mIsCompeteFinish;
    private long mTimeDifference;
    private final List<JWebSocketClient> mCompeteWSCList;
    private final List<WebSocketStatus> mCompeteStatusList;
    private final Handler mSendHandler;
    private String mSignKey;
    private Map<String, String> mConnectHeaders;
    private boolean mNoKick;
    private final ExecutorService mExecutorService = Executors.newFixedThreadPool(MAX_CONCURRENT_COUNT);

    private static final String PROTOCOL_HEAD = "://";
    private static final String WS_HEAD_PREFIX = "ws://";
    private static final String WSS_HEAD_PREFIX = "wss://";
    private static final String WEB_SOCKET_SUFFIX = "/im";
    private static final int MAX_CONCURRENT_COUNT = 5;
}
