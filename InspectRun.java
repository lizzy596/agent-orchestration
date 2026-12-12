import java.sql.*;

public class InspectRun {
    public static void main(String[] args) throws Exception {
        String runId = args[0];
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:data/orchestrator.db")) {
            System.out.println("--- NODES ---");
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT node_key, status, attempt_count, error_summary FROM dag_nodes WHERE run_id = ?")) {
                ps.setString(1, runId);
                ResultSet rs = ps.executeQuery();
                ResultSetMetaData md = rs.getMetaData();
                while (rs.next()) {
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                        System.out.print(md.getColumnLabel(i) + "=" + rs.getString(i) + (i < md.getColumnCount() ? " | " : ""));
                    }
                    System.out.println();
                }
            }

            System.out.println("--- AUDIT ---");
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM audit_events WHERE run_id = ? ORDER BY rowid")) {
                ps.setString(1, runId);
                ResultSet rs = ps.executeQuery();
                ResultSetMetaData md = rs.getMetaData();
                while (rs.next()) {
                    for (int i = 1; i <= md.getColumnCount(); i++) {
                        System.out.print(md.getColumnLabel(i) + "=" + rs.getString(i) + (i < md.getColumnCount() ? " | " : ""));
                    }
                    System.out.println();
                }
            }
        }
    }
}