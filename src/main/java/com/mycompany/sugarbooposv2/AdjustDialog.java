package com.mycompany.sugarbooposv2;

import java.awt.*;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import org.bson.Document;

/**
 * Void or refund one whole order. A reason is always required. An Admin does it directly; a Cashier needs an
 * Admin to type their username and password (manager override). Both people are saved on the record.
 */
final class AdjustDialog {

    private AdjustDialog() { }

    /** @return true if the order was voided / refunded */
    static boolean show(Component parent, PosDb db, Auth.User user, Document order, String type) {
        final boolean isVoid = "VOID".equals(type);
        final boolean direct = user.role.canVoidDirectly();
        Window owner = parent == null ? null : SwingUtilities.getWindowAncestor(parent);
        JDialog dlg = new JDialog(owner, isVoid ? "Void order" : "Refund order", Dialog.ModalityType.APPLICATION_MODAL);
        boolean[] changed = {false};

        final String orderNo = String.valueOf(order.get("orderNo"));
        Number tot = order.get("totalAmount", Number.class);
        double total = tot == null ? 0 : tot.doubleValue();

        Font input = Theme.body(Font.PLAIN, 14f);
        Ui.RoundField reason = new Ui.RoundField(Color.WHITE, Theme.LINE, Theme.INK, input);
        reason.setHorizontalAlignment(SwingConstants.LEFT);
        Ui.RoundField approver = new Ui.RoundField(Color.WHITE, Theme.LINE, Theme.INK, input);
        approver.setHorizontalAlignment(SwingConstants.LEFT);
        Ui.RoundPassword approverPw = new Ui.RoundPassword(input);
        JCheckBox restock = new JCheckBox("Return the items to stock");
        restock.setOpaque(false);
        restock.setFont(Theme.body(Font.BOLD, 12f));
        restock.setForeground(Theme.INK);
        JLabel msg = new JLabel(" ");
        msg.setFont(Theme.body(Font.BOLD, 12f));
        msg.setForeground(Color.RED.darker());
        Ui.PillButton save = new Ui.PillButton(isVoid ? "Void order" : "Refund order", Ui.PillButton.Kind.FILLED);
        Ui.PillButton cancel = new Ui.PillButton("Cancel", Ui.PillButton.Kind.OUTLINE);
        cancel.addActionListener(e -> dlg.dispose());

        JPanel body = new JPanel();
        body.setLayout(new BoxLayout(body, BoxLayout.Y_AXIS));
        body.setBackground(Theme.PAGE);
        body.setBorder(new EmptyBorder(20, 26, 18, 26));
        JLabel title = new JLabel(isVoid ? "Void this order" : "Refund this order");
        title.setFont(Theme.display(22f));
        title.setForeground(Theme.RASPBERRY);
        body.add(left(title));
        body.add(Box.createVerticalStrut(4));
        body.add(left(note(orderNo + "  -  " + Theme.peso(total))));
        body.add(Box.createVerticalStrut(2));
        body.add(left(note(isVoid
                ? "Use this for a mistake. The items go back into stock."
                : "Use this when the customer already got the items and the money is given back.")));
        body.add(Box.createVerticalStrut(14));
        body.add(left(label("Reason (required)")));
        body.add(field(reason));
        body.add(Box.createVerticalStrut(2));
        body.add(left(note("For example: wrong item ordered, customer changed their mind, spilled drink.")));
        if (!isVoid) {
            body.add(Box.createVerticalStrut(10));
            body.add(left(restock));
            body.add(left(note("Leave unticked for food that was already served.")));
        }
        if (direct) {
            body.add(Box.createVerticalStrut(12));
            body.add(left(note("You are an Admin, so this is approved by you.")));
        } else {
            body.add(Box.createVerticalStrut(14));
            body.add(left(label("Admin approval: username")));
            body.add(field(approver));
            body.add(Box.createVerticalStrut(8));
            body.add(left(label("Admin password")));
            body.add(field(approverPw));
        }
        body.add(Box.createVerticalStrut(8));
        body.add(left(msg));
        body.add(Box.createVerticalStrut(8));
        JPanel row = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        row.setOpaque(false);
        cancel.setPreferredSize(new Dimension(cancel.getPreferredSize().width, 38));
        save.setPreferredSize(new Dimension(save.getPreferredSize().width, 38));
        row.add(cancel);
        row.add(save);
        body.add(left(row));

        save.addActionListener(e -> {
            final String why = reason.getText().trim();
            int letters = 0;
            for (char c : why.toCharArray()) if (Character.isLetter(c)) letters++;
            if (why.length() < 5 || letters < 3) {
                msg.setText("Enter a clear reason (at least 5 characters).");
                return;
            }
            if (why.length() > 140) {
                msg.setText("Keep the reason under 140 characters.");
                return;
            }
            final String approverName = approver.getText().trim().toLowerCase();
            final char[] approverSecret = approverPw.getPassword();
            if (!direct && (approverName.isEmpty() || approverSecret.length == 0)) {
                msg.setText("An Admin must type their username and password.");
                return;
            }
            final boolean putBack = isVoid || restock.isSelected();
            save.setEnabled(false);
            msg.setForeground(Theme.MUTED);
            msg.setText("Saving...");
            new SwingWorker<String, Void>() {          // null = done, otherwise the message to show
                @Override protected String doInBackground() {
                    try {
                        String by = user.username, byName = user.fullName;
                        if (!direct) {
                            Document a = db.findUser(approverName);
                            if (!Auth.isActiveAdmin(a, approverSecret)) {
                                return "That is not an active Admin account, or the password is wrong.";
                            }
                            by = a.getString("username");
                            String n = a.getString("fullName");
                            byName = n == null || n.isEmpty() ? by : n;
                        }
                        db.adjustOrder(orderNo, type, why, user.username, user.fullName, by, byName, putBack);
                        return null;
                    } catch (PosDb.AlreadyAdjustedException ex) {
                        return ex.getMessage();
                    } catch (RuntimeException ex) {
                        return "Could not save. Check the internet connection and try again.";
                    } finally {
                        java.util.Arrays.fill(approverSecret, '\0');
                    }
                }

                @Override protected void done() {
                    msg.setForeground(Color.RED.darker());
                    String err;
                    try {
                        err = get();
                    } catch (Exception ex) {
                        err = "Could not save. Try again.";
                    }
                    if (err == null) {
                        changed[0] = true;
                        dlg.dispose();
                        JOptionPane.showMessageDialog(owner, isVoid ? "The order was voided."
                                : "The order was refunded. Give the customer " + Theme.peso(total) + ".");
                        return;
                    }
                    msg.setText(err);
                    save.setEnabled(true);
                }
            }.execute();
        });

        dlg.setContentPane(body);
        dlg.getRootPane().setDefaultButton(save);
        dlg.setResizable(false);
        dlg.pack();
        dlg.setSize(Math.max(dlg.getWidth(), 460), dlg.getHeight());
        dlg.setLocationRelativeTo(owner);
        dlg.setVisible(true);
        return changed[0];
    }

    private static JLabel note(String t) {
        JLabel l = new JLabel("<html><div style='width:380px'>" + t.replace("<", "&lt;") + "</div></html>");
        l.setFont(Theme.body(Font.PLAIN, 12f));
        l.setForeground(Theme.MUTED);
        return l;
    }

    private static JLabel label(String t) {
        JLabel l = new JLabel(t);
        l.setFont(Theme.body(Font.BOLD, 12f));
        l.setForeground(Theme.INK);
        l.setBorder(new EmptyBorder(0, 4, 5, 0));
        return l;
    }

    private static JComponent field(JTextField f) {
        f.setPreferredSize(new Dimension(380, 40));
        f.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
        return left(f);
    }

    private static <T extends JComponent> T left(T c) {
        c.setAlignmentX(Component.LEFT_ALIGNMENT);
        return c;
    }
}
