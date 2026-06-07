package com.nandbox.extension;

import com.nandbox.bots.api.Nandbox;
import com.nandbox.bots.api.NandboxClient;
import com.nandbox.bots.api.data.*;
import com.nandbox.bots.api.inmessages.*;
import com.nandbox.bots.api.outmessages.*;
import com.nandbox.bots.api.util.*;
import com.nandbox.bots.api.test.*;

import com.nandbox.extension.ExtensionAdapter;

import net.minidev.json.*;
import net.minidev.json.parser.JSONParser;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Properties;

public class ExtensionCustomLogic extends ExtensionAdapter {
    private Nandbox.Api api;

    private static final String TABLE_TX = "stripe_payments";
    private static final String STRIPE_API_BASE = "https://api.stripe.com";
    private static final int STRIPE_TIMEOUT_MS = 25000;

    private String stripeSecretKey;

    public static void main(String[] args) throws Exception {
        String TOKEN = "";
        Properties properties = new Properties();
        FileInputStream input = null;

        try {
            input = new FileInputStream("config.properties");
            properties.load(input);
            TOKEN = properties.getProperty("Token");
        } catch (IOException e) {
            e.printStackTrace();
        } finally {
            if (input != null) {
                try {
                    input.close();
                } catch (IOException e) {
                }
            }
        }

        NandboxClient client = NandboxClient.get();
        client.connect(TOKEN, new ExtensionCustomLogic());
    }

    @Override
    public void onConnect(Nandbox.Api api) {
        this.api = api;
        this.stripeSecretKey = readStripeSecretFromConfig();
    }

    public void onPaymentAuthorizationRequest(PaymentRequest paymentRequest) {
        if (paymentRequest == null || api == null) {
            return;
        }

        String appId = safeGetString(paymentRequest, "getAppId");
        String chatId = safeGetString(paymentRequest, "getChatId");
        long userId = safeGetLong(paymentRequest, "getUserId");
        String orderId = safeGetString(paymentRequest, "getOrderId");
        String currency = safeGetString(paymentRequest, "getCurrency");
        double totalAmount = safeGetDouble(paymentRequest, "getTotalAmount");

        String paymentMethodToken = safeGetString(paymentRequest, "getPaymentMethodToken");
        String secret = safeGetString(paymentRequest, "getSecret");

        JSONObject providerResponse = new JSONObject();
        Object status = resolveStatus("rejected");
        long debitAmountCents = 0;

        try {
            if (stripeSecretKey == null || stripeSecretKey.trim().length() == 0) {
                providerResponse.put("error", "Stripe secret key missing. Add StripeSecretKey to config.properties");
                submitPayment(chatId, userId, orderId, providerResponse, secret, currency, totalAmount, appId, status, debitAmountCents);
                return;
            }

            if (paymentMethodToken == null || paymentMethodToken.trim().length() == 0) {
                providerResponse.put("error", "Missing payment method token");
                submitPayment(chatId, userId, orderId, providerResponse, secret, currency, totalAmount, appId, status, debitAmountCents);
                return;
            }

            if (currency == null || currency.trim().length() == 0) {
                currency = "usd";
            }

            long amountCents = toCents(totalAmount);
            debitAmountCents = amountCents;

            JSONObject intent = createAndConfirmPaymentIntent(amountCents, currency, paymentMethodToken, orderId);

            String intentId = safeString(intent.get("id"));
            String intentStatus = safeString(intent.get("status"));

            providerResponse.put("stripe_payment_intent_id", intentId);
            providerResponse.put("stripe_status", intentStatus);

            if ("succeeded".equalsIgnoreCase(intentStatus)) {
                status = resolveStatus("success");
                providerResponse.put("approved", Boolean.TRUE);
            } else {
                status = resolveStatus("rejected");
                providerResponse.put("approved", Boolean.FALSE);
            }

            JSONObject tx = buildTxRecord(paymentRequest, intent);
            String ref = Utils.getUniqueId();
            DatabaseService.getInstance().set(api, tx, TABLE_TX, buildDbId(orderId, intentId), ref);

        } catch (Exception ex) {
            providerResponse.put("error", ex.getMessage() == null ? "Payment processing failed" : ex.getMessage());
            status = resolveStatus("rejected");
        }

        submitPayment(chatId, userId, orderId, providerResponse, secret, currency, totalAmount, appId, status, debitAmountCents);
    }

    public void onWebhookEvent(WebhookBody webhookBody) {
        if (webhookBody == null || api == null) {
            return;
        }

        try {
            JSONObject body = null;
            Object payload = safeInvoke(webhookBody, "getBody");
            if (payload instanceof JSONObject) {
                body = (JSONObject) payload;
            } else if (payload != null) {
                body = (JSONObject) new JSONParser(JSONParser.MODE_PERMISSIVE).parse(payload.toString());
            }

            if (body == null) {
                return;
            }

            String type = safeString(body.get("type"));
            Object dataObj = body.get("data");
            JSONObject data = (dataObj instanceof JSONObject) ? (JSONObject) dataObj : null;
            JSONObject object = null;
            if (data != null) {
                Object o = data.get("object");
                if (o instanceof JSONObject) {
                    object = (JSONObject) o;
                }
            }

            String intentId = null;
            String status = null;
            if (object != null) {
                intentId = safeString(object.get("id"));
                status = safeString(object.get("status"));
            }

            if (intentId != null && intentId.length() > 0) {
                JSONObject update = new JSONObject();
                update.put("webhook_type", type);
                update.put("stripe_status", status);
                update.put("stripe_event", body);
                String ref = Utils.getUniqueId();
                DatabaseService.getInstance().set(api, update, TABLE_TX, buildDbIdFromIntent(intentId), ref);
            }

        } catch (Exception e) {
        }
    }

    private void submitPayment(String chatId, long userId, String orderId, JSONObject providerResponse, String secret,
                              String currency, double totalAmount, String appId, Object status, long debitAmountCents) {
        if (api == null) {
            return;
        }
        if (providerResponse == null) {
            providerResponse = new JSONObject();
        }

        try {
            java.lang.reflect.Method m = api.getClass().getMethod(
                    "submitPaymentResult",
                    new Class[] { String.class, Long.TYPE, String.class, JSONObject.class, String.class, String.class, Double.TYPE, String.class, status.getClass(), Long.TYPE }
            );
            m.invoke(api, new Object[] { chatId, new Long(userId), orderId, providerResponse, secret, currency, new Double(totalAmount), appId, status, new Long(debitAmountCents) });
        } catch (Exception e) {
            try {
                java.lang.reflect.Method m2 = api.getClass().getMethod(
                        "submitPaymentResult",
                        new Class[] { String.class, Long.TYPE, String.class, JSONObject.class, String.class, String.class, Double.TYPE, String.class, resolveStatus("success").getClass(), Long.TYPE }
                );
                m2.invoke(api, new Object[] { chatId, new Long(userId), orderId, providerResponse, secret, currency, new Double(totalAmount), appId, status, new Long(debitAmountCents) });
            } catch (Exception ignore) {
            }
        }
    }

    private Object resolveStatus(String name) {
        if (name == null) {
            name = "rejected";
        }
        try {
            Class c = Class.forName("com.nandbox.bots.api.data.Status");
            return java.lang.Enum.valueOf(c, name);
        } catch (Exception e) {
            try {
                Class c2 = Class.forName("com.nandbox.bots.api.data.PaymentRequest$Status");
                return java.lang.Enum.valueOf(c2, name);
            } catch (Exception e2) {
                try {
                    Class c3 = Class.forName("com.nandbox.bots.api.data.PaymentAuthorization$Status");
                    return java.lang.Enum.valueOf(c3, name);
                } catch (Exception e3) {
                    return null;
                }
            }
        }
    }

    private JSONObject createAndConfirmPaymentIntent(long amountCents, String currency, String paymentMethodToken, String orderId) throws Exception {
        String endpoint = STRIPE_API_BASE + "/v1/payment_intents";

        StringBuilder form = new StringBuilder();
        appendForm(form, "amount", String.valueOf(amountCents));
        appendForm(form, "currency", currency.toLowerCase());
        appendForm(form, "confirm", "true");
        appendForm(form, "payment_method_data[type]", "card");
        appendForm(form, "payment_method_data[card][token]", paymentMethodToken);
        if (orderId != null && orderId.length() > 0) {
            appendForm(form, "metadata[order_id]", orderId);
        }

        String response = httpPostForm(endpoint, stripeSecretKey, form.toString());
        Object parsed = new JSONParser(JSONParser.MODE_PERMISSIVE).parse(response);
        if (!(parsed instanceof JSONObject)) {
            throw new Exception("Invalid Stripe response");
        }
        JSONObject obj = (JSONObject) parsed;
        if (obj.get("error") != null) {
            throw new Exception(extractStripeError(obj));
        }
        return obj;
    }

    private String httpPostForm(String url, String secretKey, String formBody) throws Exception {
        HttpURLConnection conn = null;
        OutputStream os = null;
        InputStream is = null;
        try {
            URL u = new URL(url);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(STRIPE_TIMEOUT_MS);
            conn.setReadTimeout(STRIPE_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Authorization", "Bearer " + secretKey);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");

            byte[] bytes = formBody.getBytes("UTF-8");
            conn.setRequestProperty("Content-Length", String.valueOf(bytes.length));

            os = conn.getOutputStream();
            os.write(bytes);
            os.flush();

            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                is = conn.getInputStream();
            } else {
                is = conn.getErrorStream();
            }

            String resp = readAll(is);
            if (code < 200 || code >= 300) {
                try {
                    Object parsed = new JSONParser(JSONParser.MODE_PERMISSIVE).parse(resp);
                    if (parsed instanceof JSONObject) {
                        JSONObject o = (JSONObject) parsed;
                        if (o.get("error") != null) {
                            throw new Exception(extractStripeError(o));
                        }
                    }
                } catch (Exception ignore) {
                }
                throw new Exception("Stripe request failed with HTTP " + code);
            }
            return resp;
        } finally {
            if (os != null) {
                try { os.close(); } catch (Exception e) {}
            }
            if (is != null) {
                try { is.close(); } catch (Exception e) {}
            }
            if (conn != null) {
                try { conn.disconnect(); } catch (Exception e) {}
            }
        }
    }

    private String readAll(InputStream is) throws Exception {
        if (is == null) {
            return "";
        }
        StringBuffer sb = new StringBuffer();
        byte[] buf = new byte[4096];
        int r;
        while ((r = is.read(buf)) != -1) {
            sb.append(new String(buf, 0, r, "UTF-8"));
        }
        return sb.toString();
    }

    private void appendForm(StringBuilder form, String key, String value) throws Exception {
        if (form.length() > 0) {
            form.append('&');
        }
        form.append(URLEncoder.encode(key, "UTF-8"));
        form.append('=');
        form.append(URLEncoder.encode(value == null ? "" : value, "UTF-8"));
    }

    private long toCents(double amount) {
        if (amount <= 0) {
            return 0;
        }
        return Math.round(amount * 100.0d);
    }

    private JSONObject buildTxRecord(PaymentRequest paymentRequest, JSONObject stripeIntent) {
        JSONObject tx = new JSONObject();
        tx.put("ts", String.valueOf(System.currentTimeMillis()));
        tx.put("order_id", safeGetString(paymentRequest, "getOrderId"));
        tx.put("chat_id", safeGetString(paymentRequest, "getChatId"));
        tx.put("user_id", String.valueOf(safeGetLong(paymentRequest, "getUserId")));
        tx.put("currency", safeGetString(paymentRequest, "getCurrency"));
        tx.put("total_amount", String.valueOf(safeGetDouble(paymentRequest, "getTotalAmount")));
        tx.put("app_id", safeGetString(paymentRequest, "getAppId"));
        if (stripeIntent != null) {
            tx.put("stripe_intent_id", safeString(stripeIntent.get("id")));
            tx.put("stripe_status", safeString(stripeIntent.get("status")));
            tx.put("stripe_intent", stripeIntent);
        }
        return tx;
    }

    private String buildDbId(String orderId, String intentId) {
        String o = orderId == null ? "" : orderId;
        String i = intentId == null ? "" : intentId;
        String id = "order_" + sanitizeId(o);
        if (i.length() > 0) {
            id = id + "__pi_" + sanitizeId(i);
        }
        if (id.length() > 128) {
            id = id.substring(0, 128);
        }
        return id;
    }

    private String buildDbIdFromIntent(String intentId) {
        String i = intentId == null ? "" : intentId;
        String id = "pi_" + sanitizeId(i);
        if (id.length() > 128) {
            id = id.substring(0, 128);
        }
        return id;
    }

    private String sanitizeId(String s) {
        if (s == null) {
            return "";
        }
        StringBuffer out = new StringBuffer();
        for (int idx = 0; idx < s.length(); idx++) {
            char c = s.charAt(idx);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                out.append(c);
            } else {
                out.append('_');
            }
        }
        return out.toString();
    }

    private String extractStripeError(JSONObject obj) {
        Object err = obj.get("error");
        if (err instanceof JSONObject) {
            JSONObject e = (JSONObject) err;
            String msg = safeString(e.get("message"));
            String type = safeString(e.get("type"));
            String code = safeString(e.get("code"));
            StringBuffer sb = new StringBuffer();
            if (type.length() > 0) {
                sb.append(type);
            }
            if (code.length() > 0) {
                if (sb.length() > 0) sb.append(":");
                sb.append(code);
            }
            if (msg.length() > 0) {
                if (sb.length() > 0) sb.append(" ");
                sb.append(msg);
            }
            String res = sb.toString();
            return res.length() > 0 ? res : "Stripe error";
        }
        return "Stripe error";
    }

    private String safeString(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private Object safeInvoke(Object target, String methodName) {
        if (target == null || methodName == null) {
            return null;
        }
        try {
            java.lang.reflect.Method m = target.getClass().getMethod(methodName, new Class[0]);
            return m.invoke(target, new Object[0]);
        } catch (Exception e) {
            return null;
        }
    }

    private String safeGetString(Object target, String methodName) {
        Object v = safeInvoke(target, methodName);
        return v == null ? "" : String.valueOf(v);
    }

    private long safeGetLong(Object target, String methodName) {
        Object v = safeInvoke(target, methodName);
        if (v == null) {
            return 0L;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (Exception e) {
            return 0L;
        }
    }

    private double safeGetDouble(Object target, String methodName) {
        Object v = safeInvoke(target, methodName);
        if (v == null) {
            return 0.0d;
        }
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(v));
        } catch (Exception e) {
            return 0.0d;
        }
    }

    private String readStripeSecretFromConfig() {
        Properties properties = new Properties();
        FileInputStream input = null;
        try {
            input = new FileInputStream("config.properties");
            properties.load(input);
            String v = properties.getProperty("StripeSecretKey");
            if (v != null && v.trim().length() > 0) {
                return v.trim();
            }
        } catch (Exception e) {
        } finally {
            if (input != null) {
                try {
                    input.close();
                } catch (IOException e) {
                }
            }
        }
        return "";
    }
}
