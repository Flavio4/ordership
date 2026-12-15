package com.rtz.ordership.mcp;

import com.rtz.ordership.dto.response.DashboardResponse;
import com.rtz.ordership.dto.response.OrderResponse;
import com.rtz.ordership.entity.enums.OrderStatus;
import com.rtz.ordership.entity.enums.PaymentStatus;
import com.rtz.ordership.service.DashboardService;
import com.rtz.ordership.service.OrderService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;

/**
 * Conector MCP (Model Context Protocol) de SOLO LECTURA para que Claude consulte OrderShip.
 *
 * Protocolo: JSON-RPC 2.0 por HTTP (POST). La URL lleva una clave secreta (MCP_SECRET) porque los conectores
 * personalizados de Claude no mandan encabezados propios. Si MCP_SECRET está vacía, el endpoint no existe (404).
 * No hay ninguna herramienta que cree, cambie o borre datos.
 */
@RestController
public class McpController {

    private static final String DEFAULT_PROTOCOL = "2025-03-26";
    private static final int MAX_LIMIT = 100;
    private static final int DEBTOR_PAGES = 5;

    private final OrderService orderService;
    private final DashboardService dashboardService;

    @Value("${app.mcp.secret:}")
    private String secret;

    public McpController(OrderService orderService, DashboardService dashboardService) {
        this.orderService = orderService;
        this.dashboardService = dashboardService;
    }

    @PostMapping("/mcp/{key}")
    public ResponseEntity<Object> handle(@PathVariable("key") String key, @RequestBody Map<String, Object> body) {
        if (secret == null || secret.isBlank() || !sameSecret(key)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        Object id = body.get("id");
        String method = String.valueOf(body.get("method"));

        // Notificaciones (sin id): no llevan respuesta
        if (id == null) {
            return ResponseEntity.accepted().build();
        }

        try {
            return switch (method) {
                case "initialize" -> ok(id, initialize(asMap(body.get("params"))));
                case "ping" -> ok(id, Map.of());
                case "tools/list" -> ok(id, Map.of("tools", tools()));
                case "tools/call" -> ok(id, callTool(asMap(body.get("params"))));
                default -> error(id, -32601, "Método no soportado: " + method);
            };
        } catch (Exception e) {
            return error(id, -32603, "Error interno");
        }
    }

    // ── Protocolo ────────────────────────────────────────────────────────

    private Map<String, Object> initialize(Map<String, Object> params) {
        Object requested = params.get("protocolVersion");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", requested instanceof String s ? s : DEFAULT_PROTOCOL);
        result.put("capabilities", Map.of("tools", Map.of()));
        result.put("serverInfo", Map.of("name", "ordership", "version", "0.1.0"));
        return result;
    }

    private List<Map<String, Object>> tools() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(tool("resumen_dashboard",
                "Resumen del negocio: pedidos y ventas de hoy, de la semana y del mes, cobrado, pendientes y entregas.",
                Map.of("type", "object", "properties", Map.of())));
        list.add(tool("listar_pedidos",
                "Lista pedidos de OrderShip, los más nuevos primero. Se puede filtrar por estado "
                        + "(PENDING, CONFIRMED, ASSIGNED, IN_TRANSIT, DELIVERED, CANCELLED), por estado de pago "
                        + "(UNPAID, PAID, PARTIAL), por texto (nombre, teléfono o número) y por días hacia atrás.",
                Map.of("type", "object", "properties", Map.of(
                        "estado", Map.of("type", "string", "description", "Estado del pedido"),
                        "pago", Map.of("type", "string", "description", "UNPAID, PAID o PARTIAL"),
                        "buscar", Map.of("type", "string", "description", "Nombre, teléfono o número de pedido"),
                        "dias", Map.of("type", "integer", "description", "Solo pedidos de los últimos N días"),
                        "limite", Map.of("type", "integer", "description", "Máximo de pedidos (hasta 100, por defecto 30)")))));
        list.add(tool("deudores",
                "Pedidos ya entregados que todavía no están pagados (los que le deben a Mara), con total adeudado.",
                Map.of("type", "object", "properties", Map.of())));
        list.add(tool("perdidas",
                "Pedidos CANCELADOS agrupados por lo que Mara escribió en la nota: NO RETIRÓ, NO PAGÓ o DEVUELTO "
                        + "(y los cancelados sin nota). Devuelve cantidades, montos de venta y cada pedido con su nota, "
                        + "para calcular cuánto se perdió. Opcional: dias.",
                Map.of("type", "object", "properties", Map.of(
                        "dias", Map.of("type", "integer", "description", "Solo pedidos de los últimos N días (por defecto todos)")))));
        list.add(tool("pedidos_por_ciudad",
                "Cantidad de pedidos por ciudad: total, entregados, pagados y cancelados, para decidir dónde sumar "
                        + "entregadores. Opcional: dias (por defecto 90).",
                Map.of("type", "object", "properties", Map.of(
                        "dias", Map.of("type", "integer", "description", "Últimos N días (por defecto 90)")))));
        return list;
    }

    private Map<String, Object> tool(String name, String description, Map<String, Object> schema) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("name", name);
        t.put("description", description);
        t.put("inputSchema", schema);
        t.put("annotations", Map.of("readOnlyHint", true, "destructiveHint", false));
        return t;
    }

    private Map<String, Object> callTool(Map<String, Object> params) {
        String name = String.valueOf(params.get("name"));
        Map<String, Object> args = asMap(params.get("arguments"));
        try {
            String text = switch (name) {
                case "resumen_dashboard" -> dashboardText();
                case "listar_pedidos" -> ordersText(args);
                case "deudores" -> debtorsText();
                case "perdidas" -> lossesText(args);
                case "pedidos_por_ciudad" -> citiesText(args);
                default -> throw new IllegalArgumentException("Herramienta desconocida: " + name);
            };
            return content(text, false);
        } catch (IllegalArgumentException e) {
            return content(e.getMessage(), true);
        } catch (Exception e) {
            return content("No pude leer los datos en este momento.", true);
        }
    }

    // ── Herramientas (solo lectura) ──────────────────────────────────────

    private String dashboardText() {
        DashboardResponse d = dashboardService.getDashboard();
        StringBuilder sb = new StringBuilder();
        sb.append("Hoy (").append(d.today()).append("): ").append(d.ordersToday()).append(" pedidos, vendido ")
                .append(money(d.revenueToday())).append(" Gs\n");
        sb.append("Semana: vendido ").append(money(d.revenueWeek())).append(" Gs\n");
        sb.append("Pendientes: ").append(d.pendingOrders()).append(" | En reparto: ").append(d.inDeliveryOrders())
                .append(" | Entregas hoy: ").append(d.deliveriesToday()).append(" | Atrasadas: ")
                .append(d.deliveriesOverdue()).append("\n");
        period(sb, "Hoy", d.todayTotals());
        period(sb, "Semana", d.week());
        period(sb, "Mes", d.month());
        period(sb, "Mes anterior (mismo tramo)", d.previousMonth());
        sb.append("Últimos 7 días:\n");
        d.lastSevenDays().forEach(day -> sb.append("  ").append(day.date()).append(": ").append(day.orders())
                .append(" pedidos, ").append(money(day.revenue())).append(" Gs, ganancia ")
                .append(money(day.profit())).append(" Gs\n"));
        return sb.toString();
    }

    private void period(StringBuilder sb, String label, DashboardResponse.Period p) {
        if (p == null) {
            return;
        }
        sb.append(label).append(" (").append(p.from()).append(" a ").append(p.to()).append("): ")
                .append(p.orders()).append(" pedidos, vendido ").append(money(p.revenue()))
                .append(" Gs, ganancia ").append(money(p.profit())).append(" Gs; cobrado ")
                .append(p.collectedOrders()).append(" pedidos por ").append(money(p.collectedRevenue()))
                .append(" Gs\n");
    }

    private String ordersText(Map<String, Object> args) {
        OrderStatus status = enumArg(OrderStatus.class, args.get("estado"));
        PaymentStatus payment = enumArg(PaymentStatus.class, args.get("pago"));
        String query = args.get("buscar") instanceof String s && !s.isBlank() ? s.trim() : null;
        int limit = clamp(intArg(args.get("limite"), 30), 1, MAX_LIMIT);
        Integer days = args.get("dias") == null ? null : clamp(intArg(args.get("dias"), 30), 1, 365);
        LocalDate from = days == null ? null : LocalDate.now().minusDays(days);

        List<OrderResponse> found = new ArrayList<>();
        int page = 0;
        long total;
        do {
            Page<OrderResponse> p = orderService.getAllOrders(status, null, null, null, query, false, false, from,
                    null, null, false, PageRequest.of(page, MAX_LIMIT, Sort.by(Sort.Direction.DESC, "createdAt")));
            total = p.getTotalPages();
            for (OrderResponse o : p.getContent()) {
                if (payment == null || o.paymentStatus() == payment) {
                    found.add(o);
                }
            }
            page++;
        } while (found.size() < limit && page < total && page < DEBTOR_PAGES);

        if (found.isEmpty()) {
            return "No hay pedidos con esos filtros.";
        }
        StringBuilder sb = new StringBuilder();
        found.stream().limit(limit).forEach(o -> sb.append(line(o)).append("\n"));
        return sb.toString();
    }

    private String debtorsText() {
        List<OrderResponse> debtors = new ArrayList<>();
        int page = 0;
        long totalPages;
        do {
            Page<OrderResponse> p = orderService.getAllOrders(OrderStatus.DELIVERED, null, null, null, null, false,
                    false, null, null, null, false,
                    PageRequest.of(page, MAX_LIMIT, Sort.by(Sort.Direction.ASC, "createdAt")));
            totalPages = p.getTotalPages();
            p.getContent().stream().filter(o -> o.paymentStatus() != PaymentStatus.PAID).forEach(debtors::add);
            page++;
        } while (page < totalPages && page < DEBTOR_PAGES);

        if (debtors.isEmpty()) {
            return "No hay pedidos entregados sin pagar.";
        }
        BigDecimal sum = debtors.stream().map(OrderResponse::amountToCollect).reduce(BigDecimal.ZERO, BigDecimal::add);
        StringBuilder sb = new StringBuilder();
        sb.append(debtors.size()).append(" pedidos entregados sin pagar, total ").append(money(sum)).append(" Gs\n");
        debtors.forEach(o -> sb.append(line(o)).append("\n"));
        if (page < totalPages) {
            sb.append("(Lista parcial: hay más pedidos entregados antiguos sin revisar.)\n");
        }
        return sb.toString();
    }

    private record Fetched(List<OrderResponse> orders, boolean partial) {
    }

    private Fetched fetchAll(OrderStatus status, LocalDate from) {
        List<OrderResponse> all = new ArrayList<>();
        int page = 0;
        long totalPages;
        do {
            Page<OrderResponse> p = orderService.getAllOrders(status, null, null, null, null, false, false, from,
                    null, null, false, PageRequest.of(page, MAX_LIMIT, Sort.by(Sort.Direction.DESC, "createdAt")));
            totalPages = p.getTotalPages();
            all.addAll(p.getContent());
            page++;
        } while (page < totalPages && page < DEBTOR_PAGES);
        return new Fetched(all, page < totalPages);
    }

    private String lossesText(Map<String, Object> args) {
        Integer days = args.get("dias") == null ? null : clamp(intArg(args.get("dias"), 365), 1, 3650);
        LocalDate from = days == null ? null : LocalDate.now().minusDays(days);
        Fetched fetched = fetchAll(OrderStatus.CANCELLED, from);

        Map<String, List<OrderResponse>> groups = new LinkedHashMap<>();
        groups.put("DEVUELTO", new ArrayList<>());
        groups.put("NO PAGÓ", new ArrayList<>());
        groups.put("NO RETIRÓ", new ArrayList<>());
        groups.put("SIN NOTA (cancelado sin marcar)", new ArrayList<>());
        for (OrderResponse o : fetched.orders()) {
            String note = normalize(o.notes());
            if (note.contains("DEVUELTO")) {
                groups.get("DEVUELTO").add(o);
            } else if (note.contains("NO PAGO")) {
                groups.get("NO PAGÓ").add(o);
            } else if (note.contains("NO RETIRO")) {
                groups.get("NO RETIRÓ").add(o);
            } else {
                groups.get("SIN NOTA (cancelado sin marcar)").add(o);
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Pedidos cancelados: ").append(fetched.orders().size()).append("\n");
        groups.forEach((label, list) -> {
            BigDecimal sum = list.stream().map(OrderResponse::amountToCollect).filter(v -> v != null)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            sb.append("\n").append(label).append(": ").append(list.size()).append(" pedidos, venta no cobrada ")
                    .append(money(sum)).append(" Gs\n");
            list.forEach(o -> sb.append("  ").append(line(o)).append("\n"));
        });
        if (fetched.partial()) {
            sb.append("\n(Lista parcial: hay más pedidos cancelados antiguos sin revisar.)\n");
        }
        return sb.toString();
    }

    private String citiesText(Map<String, Object> args) {
        int days = clamp(intArg(args.get("dias"), 90), 1, 3650);
        Fetched fetched = fetchAll(null, LocalDate.now().minusDays(days));

        Map<String, long[]> stats = new LinkedHashMap<>();
        for (OrderResponse o : fetched.orders()) {
            String city = o.addressCity() == null || o.addressCity().isBlank() ? "(sin ciudad)" : o.addressCity().trim();
            long[] s = stats.computeIfAbsent(city, k -> new long[4]);
            s[0]++;
            if (o.status() == OrderStatus.DELIVERED) {
                s[1]++;
            }
            if (o.paymentStatus() == PaymentStatus.PAID) {
                s[2]++;
            }
            if (o.status() == OrderStatus.CANCELLED) {
                s[3]++;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Pedidos de los últimos ").append(days).append(" días: ").append(fetched.orders().size()).append("\n");
        sb.append("ciudad | total | entregados | pagados | cancelados\n");
        stats.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]))
                .forEach(e -> sb.append(e.getKey()).append(" | ").append(e.getValue()[0]).append(" | ")
                        .append(e.getValue()[1]).append(" | ").append(e.getValue()[2]).append(" | ")
                        .append(e.getValue()[3]).append("\n"));
        if (fetched.partial()) {
            sb.append("(Lista parcial: hay más pedidos antiguos sin revisar.)\n");
        }
        return sb.toString();
    }

    private static String normalize(String text) {
        if (text == null) {
            return "";
        }
        return Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toUpperCase(Locale.ROOT);
    }

    private String line(OrderResponse o) {
        String ref = o.shopifyOrderName() != null ? o.shopifyOrderName() : "P-" + o.orderNumber();
        return ref + " | " + o.customerName() + " | " + o.customerPhone() + " | " + o.addressCity() + " | "
                + o.status() + " | pago " + o.paymentStatus() + " | " + money(o.amountToCollect()) + " Gs | creado "
                + o.createdAt() + noteSuffix(o);
    }

    private static String noteSuffix(OrderResponse o) {
        if (o.notes() == null || o.notes().isBlank()) {
            return "";
        }
        String note = o.notes().replaceAll("\\s+", " ").trim();
        return " | nota: " + (note.length() > 200 ? note.substring(0, 200) + "…" : note);
    }

    // ── Utilidades ───────────────────────────────────────────────────────

    private boolean sameSecret(String key) {
        return MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), secret.getBytes(StandardCharsets.UTF_8));
    }

    private static String money(BigDecimal value) {
        return value == null ? "0" : String.format("%,d", value.longValue()).replace(',', '.');
    }

    private static <E extends Enum<E>> E enumArg(Class<E> type, Object value) {
        if (!(value instanceof String s) || s.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, s.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Valor no válido: " + s);
        }
    }

    private static int intArg(Object value, int fallback) {
        return value instanceof Number n ? n.intValue() : fallback;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static Map<String, Object> content(String text, boolean isError) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(Map.of("type", "text", "text", text)));
        result.put("isError", isError);
        return result;
    }

    private static ResponseEntity<Object> ok(Object id, Object result) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", id);
        body.put("result", result);
        return ResponseEntity.ok(body);
    }

    private static ResponseEntity<Object> error(Object id, int code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", id);
        body.put("error", Map.of("code", code, "message", message));
        return ResponseEntity.ok(body);
    }
}
