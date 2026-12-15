package com.github.tvbox.osc.server;

import java.util.Map;

import fi.iki.elonen.NanoHTTPD;

/**
 * @author pj567
 * @date :2021/1/5
 * @description: 响应按键和输入
 */

public class InputRequestProcess implements RequestProcess {
    private RemoteServer remoteServer;

    public InputRequestProcess(RemoteServer remoteServer) {
        this.remoteServer = remoteServer;
    }

    @Override
    public boolean isRequest(NanoHTTPD.IHTTPSession session, String fileName) {
        if (session.getMethod() == NanoHTTPD.Method.POST) {
            switch (fileName) {
                case "/action":
                    return true;
            }
        }
        return false;
    }

    @Override
    public NanoHTTPD.Response doResponse(NanoHTTPD.IHTTPSession session, String fileName, Map<String, String> params, Map<String, String> files) {
        DataReceiver mDataReceiver = remoteServer.getDataReceiver();
        switch (fileName) {
            case "/action":
                if (params != null && params.get("do") != null) {
                    String action = params.get("do").trim();
                    // 已关闭手动添加自定义源功能，拒绝通过远程接口推送影视源或直播源地址
                    if ("api".equals(action) || "live".equals(action)) {
                        return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.FORBIDDEN, "custom source disabled");
                    }
                    if (mDataReceiver != null) {
                        switch (action) {
                            case "search": {
                                String word = params.get("word");
                                if (word != null) mDataReceiver.onTextReceived(word.trim());
                                break;
                            }
                            case "epg": {
                                String url = params.get("url");
                                if (url != null) mDataReceiver.onEpgReceived(url.trim());
                                break;
                            }
                            case "proxys": {
                                String url = params.get("url");
                                if (url != null) mDataReceiver.onProxysReceived(url.trim());
                                break;
                            }
                            case "push": {
                                // 暂未实现
                                String url = params.get("url");
                                if (url != null) mDataReceiver.onPushReceived(url.trim());
                                break;
                            }
                            case "mirror": {
                                //推送当前电影、电视剧……
                                String id = params.get("id");
                                String sourceKey = params.get("sourceKey");
                                if (id != null && sourceKey != null) {
                                    mDataReceiver.onMirrorReceived(id.trim(), sourceKey.trim());
                                    return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "mirrored");
                                }
                                return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "missing mirror params");
                            }
                        }
                    }
                }
                return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "ok");
            default:
                return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.NOT_FOUND, "Error 404, file not found.");
        }
    }
}
