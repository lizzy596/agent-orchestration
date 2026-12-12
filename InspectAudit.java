import java.sql.*;

public class InspectAudit {
    public static void main(String[] args) throws Exception {
        String runId = args[0];
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:data/orchestrator.db")) {
            System.out.println("--- AUDIT EVENTS ---");
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM audit_events WHERE run_id = ? ORDER BY rowid")) {
                ps.setString(1, runId);
                ResultSet rs = ps.executeQuery();
                ResultSetMetaData md = rs.getMetaData();
                while (rs.next()) {
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                        System.out.println("  " + md.getColumnLabel(i) + ": " + rs.getString(i));
                    }
                    System.out.println("----------------------------------------");
                }
            }
        }
    }
}