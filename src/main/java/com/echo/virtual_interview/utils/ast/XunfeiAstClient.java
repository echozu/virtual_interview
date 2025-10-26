package com.echo.virtual_interview.utils.ast;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.json.JSONArray;
import org.json.JSONObject;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 讯飞实时语音转写大模型客户端
 * 用于连接新的实时语音转写服务并处理识别结果
 */
@Slf4j
public class XunfeiAstClient {
    
    /**
     * ASR识别结果回调接口
     */
    public interface AsrResultCallback {
        /**
         * 处理识别结果
         * @param segId 语音段ID
         * @param text 识别文本
         * @param isLast 该段是否识别结束
         */
        void onResult(int segId, String text, boolean isLast);
    }
    // 配置参数
    private static final String AUDIO_ENCODE = "pcm_s16le";
    private static final String LANG = "autodialect";
    private static final String SAMPLERATE = "16000";
    private static final String BASE_WS_URL = "wss://office-api-ast-dx.iflyaisol.com/ast/communicate/v1";

    // 客户端参数
    private final String appId;
    private final String accessKeyId;
    private final String accessKeySecret;
    
    // WebSocket相关
    private WebSocketClient webSocketClient;
    private final AtomicBoolean isConnected = new AtomicBoolean(false);
    @Getter
    private String sessionId;
    
    // 回调函数
    private final AsrResultCallback messageCallback;
    private final Runnable closeCallback;

    public XunfeiAstClient(String appId, String accessKeyId, String accessKeySecret,
                          AsrResultCallback messageCallback, Runnable closeCallback) {
        this.appId = appId;
        this.accessKeyId = accessKeyId;
        this.accessKeySecret = accessKeySecret;
        this.messageCallback = messageCallback;
        this.closeCallback = closeCallback;

    }

    /**
     * 建立WebSocket连接
     */
    public boolean connect() throws Exception {
        // 生成鉴权参数
        Map<String, String> authParams = generateAuthParams();
        String paramsStr = buildParamsString(authParams);
        String fullWsUrl = BASE_WS_URL + "?" + paramsStr;
        log.info("连接讯飞实时语音转写服务: {}", fullWsUrl);

        // 创建WebSocket客户端
        webSocketClient = new WebSocketClient(new URI(fullWsUrl)) {
            @Override
            public void onOpen(ServerHandshake handshakedata) {
                isConnected.set(true);
                log.info("WebSocket连接成功");
                
                // 等待服务端初始化
                try {
                    TimeUnit.MILLISECONDS.sleep(1500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void onMessage(String message) {
                try {
                    log.debug("收到转写结果: {}", message);
                    JSONObject json = new JSONObject(message);
                    
                    // 提取会话ID
                    if ("action".equals(json.optString("msg_type"))) {
                        JSONObject data = json.optJSONObject("data");
                        if (data != null && data.has("sessionId")) {
                            sessionId = data.getString("sessionId");
                            log.info("获取到sessionId: {}", sessionId);
                        }
                    }
                    // 处理转写结果
                    else if ("result".equals(json.optString("msg_type")) && 
                             "asr".equals(json.optString("res_type"))) {
                        handleRecognitionResult(json);
                    }
                    // 处理错误信息
                    else if ("error".equals(json.optString("msg_type"))) {
                        log.error("转写服务错误: {}", message);
                    }
                } catch (Exception e) {
                    log.error("处理转写结果异常", e);
                }
            }

            @Override
            public void onClose(int code, String reason, boolean remote) {
                isConnected.set(false);
                log.info("WebSocket连接关闭, 代码: {}, 原因: {}", code, reason);
                if (closeCallback != null) {
                    closeCallback.run();
                }
            }

            @Override
            public void onError(Exception ex) {
                log.error("WebSocket错误", ex);
            }
        };

        // 连接服务器
        webSocketClient.connectBlocking(15, TimeUnit.SECONDS);
        return isConnected.get();
    }

    /**
     * 处理识别结果，提取文本内容、seg_id 和 ls 标识
     */
    private void handleRecognitionResult(JSONObject json) {
        try {
            JSONObject data = json.getJSONObject("data");
            JSONObject cn = data.getJSONObject("cn");
            JSONObject st = cn.getJSONObject("st");
            
            // 提取 seg_id 和 ls（是否为该段最后一次识别结果）
            int segId = st.optInt("seg_id", 0);
            boolean isLast = st.optBoolean("ls", false);
            
            JSONArray rtArray = st.getJSONArray("rt");
            
            StringBuilder textBuilder = new StringBuilder();
            
            // 解析多层JSON结构获取识别文本
            for (int i = 0; i < rtArray.length(); i++) {
                JSONObject rt = rtArray.getJSONObject(i);
                JSONArray wsArray = rt.getJSONArray("ws");
                
                for (int j = 0; j < wsArray.length(); j++) {
                    JSONObject ws = wsArray.getJSONObject(j);
                    JSONArray cwArray = ws.getJSONArray("cw");
                    
                    for (int k = 0; k < cwArray.length(); k++) {
                        JSONObject cw = cwArray.getJSONObject(k);
                        textBuilder.append(cw.getString("w"));
                    }
                }
            }
            
            String recognizedText = textBuilder.toString();
            if (!recognizedText.isEmpty() && messageCallback != null) {
                log.debug("seg_id={}, isLast={}, text={}", segId, isLast, recognizedText);
                messageCallback.onResult(segId, recognizedText, isLast);
            }
        } catch (Exception e) {
            log.error("解析转写结果失败", e);
        }
    }

    /**
     * 发送音频数据
     */
    public void sendAudio(byte[] audioData) {
        if (isConnected.get() && webSocketClient != null) {
            webSocketClient.send(audioData);
        } else {
            log.warn("WebSocket未连接，无法发送音频数据");
        }
    }

    /**
     * 发送结束标识
     */
    public void sendEnd() {
        if (isConnected.get() && webSocketClient != null) {
            try {
                JSONObject endMsg = new JSONObject();
                endMsg.put("end", true);
                if (sessionId != null && !sessionId.isEmpty()) {
                    endMsg.put("sessionId", sessionId);
                }
                webSocketClient.send(endMsg.toString());
                log.info("已发送结束标识: {}", endMsg);
            } catch (Exception e) {
                log.error("发送结束标识失败", e);
            }
        }
    }

    /**
     * 关闭连接
     */
    public void close() {
        if (isConnected.get() && webSocketClient != null) {
            isConnected.set(false);
            webSocketClient.close();
            log.info("WebSocket连接已关闭");
        }
    }

    /**
     * 检查连接是否打开
     */
    public boolean isOpen() {
        return webSocketClient != null && webSocketClient.isOpen();
    }

    /**
     * 生成鉴权参数
     */
    private Map<String, String> generateAuthParams() {
        Map<String, String> params = new TreeMap<>();  // TreeMap保证字典序排序

        // 固定参数
        params.put("audio_encode", AUDIO_ENCODE);
        params.put("lang", LANG);
        params.put("samplerate", SAMPLERATE);

        // 动态参数
        params.put("accessKeyId", accessKeyId);
        params.put("appId", appId);
        params.put("uuid", UUID.randomUUID().toString().replaceAll("-", ""));
        params.put("utc", getUtcTime());

        // 计算签名
        String signature = calculateSignature(params);
        params.put("signature", signature);

        return params;
    }

    /**
     * 生成UTC时间字符串（yyyy-MM-dd'T'HH:mm:ss+0800）
     */
    private String getUtcTime() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ");
        sdf.setTimeZone(TimeZone.getTimeZone("GMT+8"));
        return sdf.format(new Date());
    }

    /**
     * 计算HMAC-SHA1签名
     */
    private String calculateSignature(Map<String, String> params) {
        try {
            // 构建基础字符串
            StringBuilder baseStr = new StringBuilder();
            boolean first = true;
            for (Map.Entry<String, String> entry : params.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();

                // 跳过signature参数
                if ("signature".equals(key)) continue;
                // 过滤空值
                if (value == null || value.trim().isEmpty()) continue;

                if (!first) {
                    baseStr.append("&");
                }
                baseStr.append(URLEncoder.encode(key, StandardCharsets.UTF_8.name()))
                      .append("=")
                      .append(URLEncoder.encode(value, StandardCharsets.UTF_8.name()));
                first = false;
            }

            // HMAC-SHA1计算
            Mac mac = Mac.getInstance("HmacSHA1");
            SecretKeySpec keySpec = new SecretKeySpec(accessKeySecret.getBytes(StandardCharsets.UTF_8), "HmacSHA1");
            mac.init(keySpec);
            byte[] signBytes = mac.doFinal(baseStr.toString().getBytes(StandardCharsets.UTF_8));

            // Base64编码
            return Base64.getEncoder().encodeToString(signBytes);
        } catch (Exception e) {
            throw new RuntimeException("计算签名失败", e);
        }
    }

    /**
     * 构建参数字符串
     */
    private String buildParamsString(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (!first) {
                sb.append("&");
            }
            try {
                sb.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8.name()))
                  .append("=")
                  .append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8.name()));
            } catch (Exception e) {
                log.error("构建参数字符串失败", e);
            }
            first = false;
        }
        return sb.toString();
    }
}
