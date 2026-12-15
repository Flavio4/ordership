# Conector de Claude (MCP, solo lectura)

Permite que Claude consulte OrderShip: resumen del negocio, pedidos y quién debe. **No puede crear, cambiar ni
borrar nada.**

Código: `src/main/java/com/rtz/ordership/mcp/McpController.java`.

## Herramientas

| Herramienta | Qué hace |
|---|---|
| `resumen_dashboard` | Pedidos y ventas de hoy, semana y mes; cobrado; pendientes y entregas |
| `listar_pedidos` | Lista pedidos; filtros `estado`, `pago`, `buscar`, `dias`, `limite` |
| `deudores` | Pedidos entregados sin pagar, con el total adeudado |
| `perdidas` | Pedidos cancelados agrupados por la nota (`NO RETIRÓ`, `NO PAGÓ`, `DEVUELTO` o sin nota), con cantidades y montos |
| `pedidos_por_ciudad` | Pedidos por ciudad: total, entregados, pagados y cancelados |

## Activarlo en Railway

1. En el servicio de la app → **Variables**, agregá `MCP_SECRET` con una clave larga y aleatoria
   (por ejemplo, la misma forma que `JWT_SECRET`, 40 caracteres o más, solo letras y números).
   Sin esta variable el conector está apagado (la URL responde 404).
2. Esperá a que Railway vuelva a desplegar.
3. La dirección del conector es:

   ```
   https://<tu-dominio>.up.railway.app/mcp/<MCP_SECRET>
   ```

4. En Claude: **Ajustes → Conectores → Agregar conector personalizado**, pegá esa dirección.

## Seguridad

- La clave va dentro de la URL, porque los conectores personalizados de Claude no envían encabezados propios.
  Quien tenga la URL puede leer los pedidos: tratala como una contraseña y no la compartas.
- Para cambiarla: poné otro valor en `MCP_SECRET` y volvé a agregar el conector con la URL nueva.
- Para apagarlo: borrá la variable `MCP_SECRET`.

## Probarlo a mano

```
curl -X POST https://<dominio>/mcp/<MCP_SECRET> \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
```
