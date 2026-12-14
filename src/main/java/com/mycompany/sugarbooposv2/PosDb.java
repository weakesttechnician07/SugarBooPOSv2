/*
 * Click nbfs://nbhost/SystemFileSystem/Templates/Licenses/license-default.txt to change this license
 * Click nbfs://nbhost/SystemFileSystem/Templates/Classes/Class.java to edit this template
 */

/**
 *
 * @author mathe
 */

package com.mycompany.sugarbooposv2;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** MongoDB access for the POS: reads the shared products, saves orders and takes sold items out of stock. */
public class PosDb implements AutoCloseable {

    /** One line of an order. */
    public static class SaleLine {
        public final String sku, name, size;       // size is null for items without sizes
        public final double unitPrice;
        public final int quantity;

        public SaleLine(String sku, String name, double unitPrice, int quantity) {
            this(sku, name, null, unitPrice, quantity);
        }

        /** name is the full name shown on the receipt, for example "Strawberry Milk (Large)". */
        public SaleLine(String sku, String name, String size, double unitPrice, int quantity) {
            this.sku = sku;
            this.name = name;
            this.size = size;
            this.unitPrice = unitPrice;
            this.quantity = quantity;
        }
    }

    /** Thrown when an item does not have enough stock for the sale. */
    public static class OutOfStockException extends Exception {
        private final String itemName;

        public OutOfStockException(String itemName) {
            super("Not enough stock for " + itemName);
            this.itemName = itemName;
        }

        public String getItemName() {
            return itemName;
        }
    }

    /** Thrown when an order was already voided or refunded. */
    public static class AlreadyAdjustedException extends Exception {
        public AlreadyAdjustedException() {
            super("This order was already voided or refunded.");
        }
    }

    private final MongoClient client;
    private final MongoCollection<Document> products;
    private final MongoCollection<Document> movements;
    private final MongoCollection<Document> orders;
    private final MongoCollection<Document> users;
    private final MongoCollection<Document> adjustments;

    public PosDb(String uri, String dbName) {
        MongoClientSettings settings = MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(uri))
                .applyToClusterSettings(b -> b.serverSelectionTimeout(5, TimeUnit.SECONDS))
                .build();
        client = MongoClients.create(settings);
        MongoDatabase database = client.getDatabase(dbName);
        products = database.getCollection("products");
        movements = database.getCollection("stock_movements");
        orders = database.getCollection("orders");
        users = database.getCollection("users");
        adjustments = database.getCollection("order_adjustments");
        adjustments.createIndex(Indexes.ascending("orderNo"), new IndexOptions().unique(true));   // one void/refund per order
        adjustments.createIndex(Indexes.descending("createdAt"));
        orders.createIndex(Indexes.ascending("orderNo"), new IndexOptions().unique(true));
        orders.createIndex(Indexes.descending("paidAt"));
    }

    public List<Document> findProducts() {
        return products.find().sort(Sorts.ascending("name")).into(new ArrayList<>());
    }

    /**
     * Saves a paid order and takes its items out of stock. Each stock update only matches if enough
     * stock exists, so quantity can never go below zero. If any item is short (or saving fails),
     * the stock already taken is put back and nothing is saved.
     *
     * @param cashier username of the logged-in cashier (saved on the order and on each stock movement)
     * @return the new order number
     */
    public String recordSale(List<SaleLine> lines, double total, double cash, double change,
                             String cashier, String cashierName) throws OutOfStockException {
        Date now = new Date();
        String orderNo = "ORD-" + new SimpleDateFormat("yyyyMMdd-HHmmssSSS").format(now);
        List<SaleLine> taken = new ArrayList<>();
        try {
            List<Document> items = new ArrayList<>();
            for (SaleLine l : lines) {
                long modified = products.updateOne(
                        Filters.and(Filters.eq("sku", l.sku), Filters.gte("quantity", l.quantity)),
                        Updates.combine(Updates.inc("quantity", -l.quantity),
                                Updates.set("updatedAt", now))).getModifiedCount();
                if (modified != 1) {
                    throw new OutOfStockException(l.name);
                }
                taken.add(l);
                Document item = new Document("sku", l.sku)
                        .append("name", l.name)
                        .append("unitPrice", l.unitPrice)
                        .append("quantity", l.quantity)
                        .append("subtotal", l.unitPrice * l.quantity);
                if (l.size != null) item.append("size", l.size);      // e.g. "Large"; absent for items without sizes
                items.add(item);
            }
            orders.insertOne(new Document("orderNo", orderNo)
                    .append("items", items)
                    .append("totalAmount", total)
                    .append("cashReceived", cash)
                    .append("change", change)
                    .append("status", "paid")
                    .append("cashier", cashier)
                    .append("cashierName", cashierName)
                    .append("paidAt", now));
        } catch (OutOfStockException | RuntimeException ex) {
            for (SaleLine l : taken) {          // put the stock back
                products.updateOne(Filters.eq("sku", l.sku), Updates.inc("quantity", l.quantity));
            }
            throw ex;
        }
        // The stock history is secondary: a failure here must not undo a valid sale.
        try {
            for (SaleLine l : lines) {
                movements.insertOne(new Document("sku", l.sku)
                        .append("type", "SALE")
                        .append("quantity", l.quantity)
                        .append("note", "Order " + orderNo)
                        .append("by", cashier)
                        .append("timestamp", now));
            }
        } catch (RuntimeException ex) {
            ex.printStackTrace();
        }
        return orderNo;
    }

    // ---- users (created and managed in the Inventory app; the POS only reads them) ----

    public Document findUser(String username) {
        return users.find(Filters.eq("username", username.trim().toLowerCase())).first();
    }

    /** Own password change: checks the current password first. false = the current password was wrong. */
    public boolean changePassword(String username, char[] current, char[] fresh) {
        Document d = findUser(username);
        if (d == null) return false;
        Number it = d.get("iterations", Number.class);
        if (!Auth.matches(current, String.valueOf(d.get("salt")), String.valueOf(d.get("hash")),
                it == null ? Auth.ITERATIONS : it.intValue())) return false;
        setOwnPassword(username, fresh);
        return true;
    }

    /** After the forced change at sign in (the person just typed the temporary password). */
    public void setOwnPassword(String username, char[] fresh) {
        String[] h = Auth.newHash(fresh);
        users.updateOne(Filters.eq("username", username), Updates.combine(
                Updates.set("salt", h[0]), Updates.set("hash", h[1]),
                Updates.set("iterations", Auth.ITERATIONS),
                Updates.set("mustChangePassword", false)));
    }

    public void touchLogin(String username) {
        users.updateOne(Filters.eq("username", username), Updates.set("lastLoginAt", new Date()));
    }

    // ---- saved orders ----

    /** Paid orders with from <= paidAt < to, newest first. cashier = null means everybody's orders. */
    public List<Document> findOrders(Date from, Date to, String cashier) {
        Bson filter = Filters.and(Filters.gte("paidAt", from), Filters.lt("paidAt", to));
        if (cashier != null) filter = Filters.and(filter, Filters.eq("cashier", cashier));
        return orders.find(filter).sort(Sorts.descending("paidAt")).into(new ArrayList<>());
    }

    // ---- voids and refunds (the original order is never changed) ----

    public Document findOrder(String orderNo) {
        return orders.find(Filters.eq("orderNo", orderNo)).first();
    }

    /** The void/refund records of the given orders, by order number. */
    public Map<String, Document> findAdjustments(Collection<String> orderNos) {
        Map<String, Document> out = new HashMap<>();
        if (orderNos.isEmpty()) return out;
        for (Document d : adjustments.find(Filters.in("orderNo", orderNos))) out.put(d.getString("orderNo"), d);
        return out;
    }

    /**
     * Voids or refunds a whole order. type = "VOID" or "REFUND". The record goes into order_adjustments (a unique
     * index on orderNo means an order can only be adjusted once). If restock is true the items go back into stock
     * and a movement is written for each one. If putting the stock back fails, everything is undone.
     */
    public void adjustOrder(String orderNo, String type, String reason, String cashier, String cashierName,
                            String approvedBy, String approvedByName, boolean restock) throws AlreadyAdjustedException {
        Document order = findOrder(orderNo);
        if (order == null) throw new IllegalStateException("Order " + orderNo + " was not found.");
        Date now = new Date();
        Number total = order.get("totalAmount", Number.class);
        try {
            adjustments.insertOne(new Document("orderNo", orderNo)
                    .append("type", type)
                    .append("amount", total == null ? 0.0 : total.doubleValue())
                    .append("reason", reason)
                    .append("cashier", cashier)
                    .append("cashierName", cashierName)
                    .append("approvedBy", approvedBy)
                    .append("approvedByName", approvedByName)
                    .append("restocked", restock)
                    .append("createdAt", now));
        } catch (MongoWriteException ex) {
            if (ex.getError().getCode() == 11000) throw new AlreadyAdjustedException();
            throw ex;
        }
        if (!restock) return;
        List<Object[]> back = new ArrayList<>();        // {sku, quantity} put back so far
        try {
            Object raw = order.get("items");
            if (raw instanceof List) {
                for (Object o : (List<?>) raw) {
                    if (!(o instanceof Map)) continue;
                    Object sku = ((Map<?, ?>) o).get("sku"), q = ((Map<?, ?>) o).get("quantity");
                    if (sku == null || !(q instanceof Number)) continue;
                    int n = ((Number) q).intValue();
                    products.updateOne(Filters.eq("sku", sku.toString()),
                            Updates.combine(Updates.inc("quantity", n), Updates.set("updatedAt", now)));
                    back.add(new Object[]{sku.toString(), n});
                }
            }
        } catch (RuntimeException ex) {
            for (Object[] r : back) {
                try {
                    products.updateOne(Filters.eq("sku", r[0]), Updates.inc("quantity", -(Integer) r[1]));
                } catch (RuntimeException ignored) {
                    // best effort
                }
            }
            adjustments.deleteOne(Filters.eq("orderNo", orderNo));
            throw ex;
        }
        // The stock history is secondary: a failure here must not undo a valid void.
        try {
            for (Object[] r : back) {
                movements.insertOne(new Document("sku", r[0])
                        .append("type", type)
                        .append("quantity", r[1])
                        .append("note", ("VOID".equals(type) ? "Void of " : "Refund of ") + orderNo
                                + " (approved by " + approvedBy + ")")
                        .append("by", cashier)
                        .append("timestamp", now));
            }
        } catch (RuntimeException ex) {
            ex.printStackTrace();
        }
    }

    @Override
    public void close() {
        client.close();
    }
}