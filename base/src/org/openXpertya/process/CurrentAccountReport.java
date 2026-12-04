package org.openXpertya.process;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;

import org.openXpertya.cc.CurrentAccountQuery;
import org.openXpertya.model.MCurrency;
import org.openXpertya.model.MDocType;
import org.openXpertya.util.DB;
import org.openXpertya.util.Env;
import org.openXpertya.util.Util;

public class CurrentAccountReport extends SvrProcess {

	/** Entidad Comercial de los comprobantes a consultar */
	private Integer p_C_BPartnerID;
	/** Fecha inicial del rango de fechas de la transacción */
	private Timestamp p_DateTrx_From;
	/** Fecha final del rango de fechas de la transacción */
	private Timestamp p_DateTrx_To;
	/** Organización de los comprobantes a consultar */
	private Integer p_AD_Org_ID;
	/** Tipo de documento de los comprobantes a consultar */
	private Integer p_C_DocType_ID;
	/** Tipo de Cuenta del Reporte: Cliente o Proveedor */
	private String p_AccountType;
	/** Incluir pedidos no facturados en el informe */
	private boolean p_includeOpenOrders;
	private String p_includeOpenOrders_char;
	/** Mostrar detalle de Cobros y Pagos en el informe */
	private boolean p_ShowDetailedReceiptsPayments;
	private String p_ShowDetailedReceiptsPayments_char;

	/** Signo de documentos que son débitos (depende de p_AccountType) */
	private int debit_signo_issotrx;
	/** Signo de documentos que son créditos (depende de p_AccountType) */
	private int credit_signo_isotrx;
	/** Moneda en la que trabaja la compañía */
	private int client_Currency_ID;

	/**
	 * Importe acumulado del Crédito hasta la fecha inicial parámetro
	 * p_DateTrx_From
	 */
	private BigDecimal acumCredit = BigDecimal.ZERO;
	/**
	 * Importe acumulado del Débito hasta la fecha inicial parámetro
	 * p_DateTrx_From
	 */
	private BigDecimal acumDebit = BigDecimal.ZERO;
	/**
	 * Importe acumulado del Saldo hasta la fecha inicial parámetro
	 * p_DateTrx_From
	 */
	private BigDecimal acumBalance = BigDecimal.ZERO;
	
	/** Generador de consultas de cuenta corriente */
	private CurrentAccountQuery currentAccountQuery;

	/** Usar fecha/tasa propia del documento para convertir importes */
	private boolean p_documentConvertRate = true;
	
	/** Condición de los comprobantes: Efectivo, Cuenta Corriente, Todos */
	private String condition;
	
	/** Tipos de documento segun columna documenttable de v_documents */
	protected static final String DOC_INVOICE = "C_Invoice";
	protected static final String DOC_PAYMENT = "C_Payment";
	protected static final String DOC_CASHLINE = "C_CashLine";
	protected static final String DOC_ALLOCATIONHDR = "C_AllocationHdr";

	/** Incluír SNCP */
	private boolean p_includeCreditNoteRequest = false;
	private String p_includeCreditNoteRequest_char;
	
	protected void prepare() {
		ProcessInfoParameter[] para = getParameter();

		for (int i = 0; i < para.length; i++) {
			String name = para[i].getParameterName();

			if (name.equalsIgnoreCase("C_BPartner_ID")) {
				p_C_BPartnerID = ((BigDecimal) para[i].getParameter())
						.intValue();
			} else if (name.equalsIgnoreCase("IncludeOpenOrders")) {
				p_includeOpenOrders_char = (String) para[i].getParameter();
				p_includeOpenOrders = "Y".equals((String) para[i]
						.getParameter());
			} else if (name.equalsIgnoreCase("ShowDetailedReceiptsPayments")) {
				p_ShowDetailedReceiptsPayments_char = (String) para[i]
						.getParameter();
				p_ShowDetailedReceiptsPayments = "Y".equals((String) para[i]
						.getParameter());
			} else if (name.equalsIgnoreCase("DateTrx")) {
				p_DateTrx_From = (Timestamp) para[i].getParameter();
				p_DateTrx_To = (Timestamp) para[i].getParameter_To();
			} else if (name.equalsIgnoreCase("accounttype")) {
				p_AccountType = (String) para[i].getParameter();
			} else if (name.equalsIgnoreCase("AD_Org_ID")) {
				BigDecimal tmp = (BigDecimal) para[i].getParameter();
				p_AD_Org_ID = tmp == null ? null : tmp.intValue();
			} else if (name.equalsIgnoreCase("C_DocType_ID")) {
				BigDecimal tmp = (BigDecimal) para[i].getParameter();
				p_C_DocType_ID = tmp == null ? null : tmp.intValue();
			} else if (name.equalsIgnoreCase("Condition")) {
				condition = (String) para[i].getParameter();
			} else if (name.equalsIgnoreCase("C_Currency_ID")) {
				BigDecimal tmp = (BigDecimal) para[i].getParameter();
				client_Currency_ID = tmp == null ? 0 : tmp.intValue();
			} else if (name.equalsIgnoreCase("IncludeCreditNotesRequest")) {
				p_includeCreditNoteRequest = "Y".equals((String) para[i].getParameter());
				p_includeCreditNoteRequest_char = (String)para[i].getParameter();
			} else if (CurrentAccountQuery.isConversionRateDateParameter(name)) {
				p_documentConvertRate = CurrentAccountQuery.getDocumentConvertRate(para[i].getParameter(), p_documentConvertRate);
			} 
			else {
				log.log(Level.SEVERE, "prepare - Unknown Parameter: " + name);
			}
		}

		// Reporte de Cta Corriente de Cliente o Proveedor.
		// +-------------------------+--------------------------+
		// | Cta Corriente Cliente | Cta Corriente Proveedor |
		// +-------------------------+--------------------------+
		// | Debitos = Signo 1 | Debitos = Signo -1 |
		// | Créditos = Signo -1 | Créditos = Signo 1 |
		// +-------------------------+--------------------------+
		debit_signo_issotrx = getDebitSignoIsSOTrx();
		credit_signo_isotrx = getCreditSignoIsSOTrx();

		// Moneda de la compañía utilizada para conversión de montos de
		// documentos. (Si no se setea por parámetro, toma moneda base del sistema) 
		if (client_Currency_ID == 0)  
			client_Currency_ID = Env.getContextAsInt(getCtx(), "$C_Currency_ID");
		// Generador de consulta de cuenta corriente
		setCurrentAccountQuery(buildCurrentAccountQuery());
	}

	@Override
	protected String doIt() throws Exception {

		// delete all rows older than a week
		DB.executeUpdate("DELETE FROM T_CUENTACORRIENTE WHERE DATECREATED < ('now'::text)::timestamp(6) - interval '7 days'");
		// delete all rows in table with the given ad_pinstance_id
		DB.executeUpdate("DELETE FROM T_CUENTACORRIENTE WHERE AD_PInstance_ID = "
				+ getAD_PInstance_ID());

		// Saldo acumulado, por defecto es 0.
		acumBalance = BigDecimal.ZERO;

		// Si se ingresó un filtro de fecha de inicio, entonces se calcula el
		// saldo acumulado
		// a partir de todos los comprobantes que tiene fecha de transacción
		// menor a la
		// fecha inicial seteada para el reporte.
		if (p_DateTrx_From != null) {
			calculateBalance();
		}

		PreparedStatement pstmt = null;
		ResultSet rs = null;

		try {
			pstmt = DB.prepareStatement(getCurrentAccountQuery().getQuery(),
					get_TrxName(), true);
			int i = 1;
			// Parámetros de sqlDoc
			
			// Parámetros para el filtro de fechas
			if (p_DateTrx_From != null)
				i = pstmtSetParam(i, p_DateTrx_From, pstmt);
			
			i = pstmtSetParam(i, p_DateTrx_To != null ? p_DateTrx_To : new Timestamp(System.currentTimeMillis()), pstmt);

			rs = pstmt.executeQuery();

			int subIndice = 0;
			int trx_Org_ID = p_AD_Org_ID != null ? p_AD_Org_ID : Env
					.getContextAsInt(getCtx(), "#AD_Org_ID");
			StringBuffer usql = new StringBuffer();

			if (p_DateTrx_From != null) {
				subIndice++;
				// insert first row: before query balance period
				// Field used for 'date field' in temporary table: DATETRX
				usql.append(" INSERT INTO T_CUENTACORRIENTE (SUBINDICE, IncludeOpenOrders, ShowDetailedReceiptsPayments, AD_CLIENT_ID, AD_ORG_ID, AD_PINSTANCE_ID, ISO_CODE, AMOUNT, DEBE, HABER, SALDO, NUMEROCOMPROBANTE, C_BPARTNER_ID, ACCOUNTTYPE, DATETRX, C_DOCTYPE_ID, Condition, IncludeCreditNotesRequest, C_Currency_ID) "
						+ " VALUES ("
						+ subIndice
						+ ", '"
						+ p_includeOpenOrders_char
						+ "', '"
						+ p_ShowDetailedReceiptsPayments_char
						+ "', "
						+ getAD_Client_ID()
						+ ", "
						+ trx_Org_ID
						+ " , "
						+ getAD_PInstance_ID()
						+ ", '"
						+ "', "
						+ BigDecimal.ZERO
						+ ", "
						+ acumDebit
						+ ", "
						+ acumCredit
						+ ", "
						+ acumBalance.multiply(new BigDecimal((p_AccountType.equals("C") ? 1 : -1)))
						+ ", 'Saldo Inicial', "
						+ p_C_BPartnerID
						+ ", '"
						+ p_AccountType
						+ "', '"
						+ p_DateTrx_From + "', NULL"
						+ ", "
						+ "'"+getCondition()+"'"
						+ ", "
						+ "'"+p_includeCreditNoteRequest_char+"'"
						+ ", "
						+ client_Currency_ID
						+ ");");
			}

			BigDecimal credit = null;
			BigDecimal debit = null;
			Map<String, Integer> documents = new HashMap<String, Integer>();
			String documentKey;
			// process rs & insert rows in table
			while (rs.next()) {
				documentKey = rs.getString("documenttable")
						+ "_"
						+ rs.getString("document_id")
						+ (Util.isEmpty(rs.getInt("c_invoicepayschedule_id"),
								true) ? "" : "_"
								+ rs.getInt("c_invoicepayschedule_id"));
				if(documents.get(documentKey) == null){
					Timestamp fechaVencimiento = null;
					if (!p_ShowDetailedReceiptsPayments) {
						// Obtengo la última fecha de vencimiento de la factura, si
						// es que tiene.
						String sqlFechaVen = "select MAX(duedate) from libertya.c_invoicepayschedule ipc inner join c_invoice i on (ipc.c_invoice_id = i.c_invoice_id) where (i.c_invoice_id = '"
								+ rs.getString("document_id")
								+ "') and ('"
								+ rs.getString("documenttable")
								+ "' = 'C_Invoice')";
						PreparedStatement pstmFechaVen = DB.prepareStatement(
								sqlFechaVen, get_TrxName(), true);
						ResultSet rsFechaVen = pstmFechaVen.executeQuery();
						if (rsFechaVen.next()) {
							fechaVencimiento = rsFechaVen.getTimestamp(1);
						}
					} else
						fechaVencimiento = rs.getTimestamp("duedate");
	
					credit = rs.getBigDecimal("Credit");
					debit = rs.getBigDecimal("Debit");
					int currencyID = rs.getInt("C_Currency_ID");
					// Validación de Conversión de monedas.
					// En caso de no existir una conversión entre la moneda del
					// documento y la moneda de
					// la compañía, entonces el monto Debit y Credit serán NULL.
					if ((credit == null || debit == null)
							&& currencyID != client_Currency_ID) {
						String fromISO = MCurrency
								.getISO_Code(getCtx(), currencyID);
						String toISO = MCurrency.getISO_Code(getCtx(),
								client_Currency_ID);
						log.severe("No Currency Conversion from " + fromISO
								+ " to " + toISO);
						throw new Exception(
								"@" + (p_DateTrx_To != null ? "NoCurrencyConversionDateTo" : "NoCurrencyConversion")
										+ "@" + " (" + fromISO + "->" + toISO + ")");
					}
					
					// Un renglón por comprobante, salvo los recibos y órdenes de pago
					// cuando se pide el detalle: uno por cada medio de cobro/pago
					for (ReportLine line : getReportLines(rs, debit, credit)) {
						subIndice++;
						// ANTONIO: La cuenta es al reves acumBalance =
						// acumBalance.add(credit.subtract(debit));
						acumBalance = acumBalance.add(line.debit.subtract(line.credit));
						usql.append(" INSERT INTO T_CUENTACORRIENTE (SUBINDICE, IncludeOpenOrders, ShowDetailedReceiptsPayments, AD_CLIENT_ID, AD_ORG_ID, AD_PINSTANCE_ID, ISO_CODE, AMOUNT, DEBE, HABER, SALDO, NUMEROCOMPROBANTE, C_BPARTNER_ID, ACCOUNTTYPE, DATETRX, C_DOCTYPE_ID, C_INVOICE_ID, C_PAYMENT_ID, C_CASHLINE_ID, C_ALLOCATIONHDR_ID, duedate, Condition,IncludeCreditNotesRequest, C_Currency_ID) "
								+ " VALUES ("
								+ subIndice
								+ ", '"
								+ p_includeOpenOrders_char
								+ "', '"
								+ p_ShowDetailedReceiptsPayments_char
								+ "', "
								+ getAD_Client_ID()
								+ ", "
								+ trx_Org_ID
								+ " , "
								+ getAD_PInstance_ID()
								+ " ,'"
								+ MCurrency.getISO_Code(getCtx(), currencyID)
								+ "', "
								+ line.amount
								+ ", "
								+ line.debit
								+ ", "
								+ line.credit
								+ ", "
								+ acumBalance.multiply(new BigDecimal((p_AccountType.equals("C") ? 1 : -1)))
								+ ", '"
								// dREHER Ago 26 - se escapa la comilla simple del DocumentNo para no romper la sintaxis del INSERT
								+ String.valueOf(line.documentNo).replace("'", "''")
								+ "', "
								+ p_C_BPartnerID
								+ ", '"
								+ p_AccountType
								+ "', '"
								+ rs.getTimestamp("DateAcct")
								+ "', "
								+ line.docTypeID
								+ ", ");
		
						// Factura, pago/cheque, linea de caja y recibo agrupado
						usql.append(line.invoiceID).append(", ")
								.append(line.paymentID).append(", ")
								.append(line.cashLineID).append(", ")
								.append(line.allocationID).append(" , ");
		
						// Si se tiene una fecha de vencimiento se inserta
						if (fechaVencimiento != null) {
							usql.append("'" + fechaVencimiento + "'");
						} else
							usql.append("NULL");
						
						usql.append(" , '"+(getCondition())+"'");
						usql.append(" , '"+p_includeCreditNoteRequest_char+"'");
						usql.append(" , "+client_Currency_ID);
						usql.append(" ); ");
					}
					documents.put(documentKey, trx_Org_ID);
				}
			}

			// incorporar los pedidos no facturados (parcial o total)
			if (p_includeOpenOrders)
				usql.append(appendOrdersNotInvoiced(subIndice, trx_Org_ID));

			// incorporar las SNCP
			if(p_includeCreditNoteRequest){
				usql.append(appendSNCP(subIndice, trx_Org_ID));
			}
			
			if (usql.length() > 0)
				// Se insertan todas las líneas en la tabla.
				// dREHER Ago 26 - se omite la conversion Oracle->Postgres para este INSERT masivo (mismo problema
				// detectado en BalanceReport.java: Convert.convertIt() corta la sentencia si el DocumentNo u otro
				// texto libre contiene el patron " / ", tirando una excepcion con todo el SQL crudo en pantalla)
				DB.executeUpdate(usql.toString(), false, get_TrxName(), true);

		} catch (SQLException e) {
			log.log(Level.SEVERE, "Fill T_CuentaCorriente error", e);
			throw new Exception("Current Account Error", e);
		}
		return "";
	}

	/** Renglón a insertar en la tabla temporal del informe */
	private static class ReportLine {
		private BigDecimal amount;
		private BigDecimal debit;
		private BigDecimal credit;
		private String documentNo;
		private int docTypeID;
		private Integer invoiceID;
		private Integer paymentID;
		private Integer cashLineID;
		private Integer allocationID;
	}

	/** Medio de cobro/pago incluido en un recibo u orden de pago */
	private static class AllocationMedium {
		private int docTypeID;
		private String documentNo;
		private Integer invoiceID;
		private Integer paymentID;
		private Integer cashLineID;
		/** Importe en la moneda de la asignación */
		private BigDecimal amount;
		/** Línea de caja de una asignación en cero: el importe viene con su signo */
		private boolean signedCashAmount;
	}

	/**
	 * @return los renglones del informe para el registro actual de la consulta.
	 *         Es uno solo, salvo que se pida el detalle de cobros y pagos y el
	 *         registro sea un recibo u orden de pago con medios para abrir
	 */
	private List<ReportLine> getReportLines(ResultSet rs, BigDecimal debit, BigDecimal credit) throws SQLException {
		String documentTable = rs.getString("documenttable");
		int documentID = rs.getInt("document_id");

		ReportLine line = new ReportLine();
		line.amount = rs.getBigDecimal("Amount");
		line.debit = debit;
		line.credit = credit;
		line.documentNo = rs.getString("DocumentNo");
		line.docTypeID = rs.getString("tipo_doc").equalsIgnoreCase("Imputación Manual") ? 1 : rs.getInt("C_DocType_ID");
		line.invoiceID = DOC_INVOICE.equals(documentTable) ? documentID : null;
		line.paymentID = DOC_PAYMENT.equals(documentTable) ? documentID : null;
		line.cashLineID = DOC_CASHLINE.equals(documentTable) ? documentID : null;
		line.allocationID = DOC_ALLOCATIONHDR.equals(documentTable) ? documentID : null;

		if (!p_ShowDetailedReceiptsPayments || !DOC_ALLOCATIONHDR.equals(documentTable)) {
			return Collections.singletonList(line);
		}

		List<ReportLine> detail = getAllocationDetailLines(line, getAllocationMedia(documentID),
				rs.getInt("C_Currency_ID"));
		return detail.isEmpty() ? Collections.singletonList(line) : detail;
	}

	/**
	 * Abre el renglón de un recibo u orden de pago en un renglón por medio. La
	 * suma de Debe menos Haber es siempre la del renglón original, de modo que
	 * el saldo no cambia: lo que no explican los medios (descuentos, ajustes,
	 * diferencias de cambio) se informa en un renglón de ajuste.
	 */
	private List<ReportLine> getAllocationDetailLines(ReportLine total, List<AllocationMedium> media, int currencyID) {
		List<ReportLine> lines = new ArrayList<ReportLine>();
		boolean isCredit = total.credit.abs().compareTo(total.debit.abs()) >= 0;
		BigDecimal value = isCredit ? total.credit : total.debit;
		BigDecimal otherValue = isCredit ? total.debit : total.credit;
		if (media.isEmpty() || value.signum() == 0) {
			return lines;
		}

		// En otra moneda, el importe convertido se reparte en proporción
		BigDecimal rate = BigDecimal.ONE;
		if (currencyID != client_Currency_ID) {
			if (total.amount.signum() == 0) {
				return lines;
			}
			rate = value.divide(total.amount, 12, BigDecimal.ROUND_HALF_UP);
		}

		BigDecimal signedCash = BigDecimal.ZERO;
		for (AllocationMedium medium : media) {
			if (medium.signedCashAmount) {
				signedCash = signedCash.add(medium.amount);
			}
		}

		BigDecimal remaining = value;
		for (AllocationMedium medium : media) {
			BigDecimal amount = medium.signedCashAmount && signedCash.signum() < 0 ? medium.amount.negate() : medium.amount;
			BigDecimal converted = amount.multiply(rate).setScale(2, BigDecimal.ROUND_HALF_UP);
			ReportLine line = newDetailLine(total, amount, converted, isCredit);
			line.documentNo = medium.documentNo;
			line.docTypeID = medium.docTypeID;
			line.invoiceID = medium.invoiceID;
			line.paymentID = medium.paymentID;
			line.cashLineID = medium.cashLineID;
			lines.add(line);
			remaining = remaining.subtract(converted);
		}

		remaining = remaining.setScale(2, BigDecimal.ROUND_HALF_UP);
		// Si los medios no guardan relación con el importe del renglón, no se abre
		if (remaining.abs().compareTo(value.abs()) > 0) {
			return new ArrayList<ReportLine>();
		}
		if (remaining.signum() != 0) {
			if (currencyID != client_Currency_ID
					&& remaining.abs().compareTo(new BigDecimal("0.01").multiply(new BigDecimal(media.size()))) <= 0) {
				// Redondeo de la conversión: se absorbe en el último medio
				ReportLine last = lines.get(lines.size() - 1);
				if (isCredit) {
					last.credit = last.credit.add(remaining);
				} else {
					last.debit = last.debit.add(remaining);
				}
			} else {
				BigDecimal amount = remaining.divide(rate, 2, BigDecimal.ROUND_HALF_UP);
				// Un ajuste negativo se muestra en la columna contraria
				ReportLine adjustment = newDetailLine(total, amount.abs(), remaining.abs(),
						remaining.signum() > 0 ? isCredit : !isCredit);
				adjustment.documentNo = "Ajuste " + total.documentNo;
				lines.add(adjustment);
			}
		}

		// Importe ya aplicado de un recibo adelantado (columna contraria)
		if (otherValue.signum() != 0) {
			ReportLine applied = newDetailLine(total, otherValue.divide(rate, 2, BigDecimal.ROUND_HALF_UP), otherValue,
					!isCredit);
			applied.documentNo = "Aplicado " + total.documentNo;
			lines.add(applied);
		}

		return lines;
	}

	private ReportLine newDetailLine(ReportLine total, BigDecimal amount, BigDecimal converted, boolean isCredit) {
		ReportLine line = new ReportLine();
		line.amount = amount;
		line.debit = isCredit ? BigDecimal.ZERO : converted;
		line.credit = isCredit ? converted : BigDecimal.ZERO;
		line.docTypeID = total.docTypeID;
		// Se conserva el vínculo al recibo u orden de pago
		line.allocationID = total.allocationID;
		return line;
	}

	/**
	 * @return retenciones, cobros/pagos y líneas de caja incluidos en la
	 *         asignación. Las notas de crédito no se incluyen porque ya tienen
	 *         su propio renglón en el informe
	 */
	private List<AllocationMedium> getAllocationMedia(int allocationHdrID) throws SQLException {
		List<AllocationMedium> media = new ArrayList<AllocationMedium>();
		PreparedStatement pstmt = null;
		ResultSet rs = null;
		try {
			pstmt = DB.prepareStatement(getAllocationMediaQuery(), get_TrxName(), true);
			pstmt.setInt(1, allocationHdrID);
			pstmt.setInt(2, allocationHdrID);
			pstmt.setInt(3, allocationHdrID);
			rs = pstmt.executeQuery();
			while (rs.next()) {
				AllocationMedium medium = new AllocationMedium();
				medium.docTypeID = rs.getInt("c_doctype_id");
				medium.documentNo = rs.getString("documentno");
				medium.invoiceID = getNullableInt(rs, "c_invoice_id");
				medium.paymentID = getNullableInt(rs, "c_payment_id");
				medium.cashLineID = getNullableInt(rs, "c_cashline_id");
				medium.amount = rs.getBigDecimal("amount");
				medium.signedCashAmount = "Y".equals(rs.getString("signedcashamount"));
				if (medium.amount == null) {
					// Sin cotización no se puede abrir: se deja el renglón original
					return new ArrayList<AllocationMedium>();
				}
				if (medium.amount.signum() != 0) {
					media.add(medium);
				}
			}
		} finally {
			DB.close(rs, pstmt);
		}
		return media;
	}

	private Integer getNullableInt(ResultSet rs, String column) throws SQLException {
		int value = rs.getInt(column);
		return rs.wasNull() ? null : value;
	}

	protected String getAllocationMediaQuery() {
		// En los recibos adelantados (RCA/OPA) las líneas se graban en cero y
		// el importe es el del propio medio
		return " SELECT 1 AS orden, i.c_doctypetarget_id AS c_doctype_id, i.documentno::text AS documentno, "
				+ " i.c_invoice_id, NULL::integer AS c_payment_id, NULL::integer AS c_cashline_id, "
				+ " CASE WHEN ah.allocationtype IN ('RCA', 'OPA') THEN i.grandtotal ELSE SUM(al.amount) END AS amount, "
				+ " 'N'::text AS signedcashamount "
				+ " FROM c_allocationline al "
				+ " INNER JOIN c_allocationhdr ah ON ah.c_allocationhdr_id = al.c_allocationhdr_id "
				+ " INNER JOIN c_invoice i ON i.c_invoice_id = al.c_invoice_credit_id "
				+ " INNER JOIN c_doctype dt ON dt.c_doctype_id = i.c_doctypetarget_id "
				+ " WHERE al.c_allocationhdr_id = ? AND al.isactive = 'Y' "
				+ " AND al.c_payment_id IS NULL AND al.c_cashline_id IS NULL "
				+ " AND dt.doctypekey IN ('RTR', 'RCR', 'RTI', 'RCI') "
				+ " GROUP BY i.c_doctypetarget_id, i.documentno, i.c_invoice_id, i.grandtotal, ah.allocationtype "
				+ " UNION ALL "
				+ " SELECT 2, p.c_doctype_id, p.documentno::text, "
				+ " NULL::integer, p.c_payment_id, NULL::integer, "
				+ " CASE WHEN ah.allocationtype IN ('RCA', 'OPA') THEN currencyconvert(p.payamt, p.c_currency_id, ah.c_currency_id, "
				+ " p.dateacct::timestamp with time zone, p.c_conversiontype_id, p.ad_client_id, p.ad_org_id) "
				+ " ELSE SUM(al.amount) END, 'N'::text "
				+ " FROM c_allocationline al "
				+ " INNER JOIN c_allocationhdr ah ON ah.c_allocationhdr_id = al.c_allocationhdr_id "
				+ " INNER JOIN c_payment p ON p.c_payment_id = al.c_payment_id "
				+ " WHERE al.c_allocationhdr_id = ? AND al.isactive = 'Y' "
				+ " GROUP BY p.c_doctype_id, p.documentno, p.c_payment_id, p.payamt, p.c_currency_id, p.dateacct, "
				+ " p.c_conversiontype_id, p.ad_client_id, p.ad_org_id, ah.c_currency_id, ah.allocationtype "
				+ " UNION ALL "
				+ " SELECT 3, 0, 'Diario de Caja - Nro. Línea ' || trunc(cl.line)::text, "
				+ " NULL::integer, NULL::integer, cl.c_cashline_id, "
				// Las asignaciones en cero del Libro de Caja toman el importe de la línea
				+ " CASE WHEN ah.allocationtype IN ('RCA', 'OPA') THEN ABS(cl.amount) "
				+ " WHEN ah.grandtotal = 0 THEN cl.amount ELSE SUM(al.amount) END, "
				+ " CASE WHEN ah.grandtotal = 0 THEN 'Y'::text ELSE 'N'::text END "
				+ " FROM c_allocationline al "
				+ " INNER JOIN c_allocationhdr ah ON ah.c_allocationhdr_id = al.c_allocationhdr_id "
				+ " INNER JOIN c_cashline cl ON cl.c_cashline_id = al.c_cashline_id "
				+ " WHERE al.c_allocationhdr_id = ? AND al.isactive = 'Y' AND al.c_payment_id IS NULL "
				+ " GROUP BY cl.line, cl.c_cashline_id, cl.amount, ah.grandtotal, ah.allocationtype "
				+ " ORDER BY orden, documentno ";
	}

	private void calculateBalance() throws Exception {
		StringBuffer sqlBalance = new StringBuffer();
		sqlBalance
				.append(" SELECT COALESCE(SUM(t.Credit),0.0) AS Credit, COALESCE(SUM(t.Debit),0.0) AS Debit ");
		sqlBalance.append(" FROM ( ");
		sqlBalance.append(getCurrentAccountQuery().getAllDocumentsQuery(" AND d.DateTrx::date < ?::date "));
		sqlBalance.append(" ) t");

		PreparedStatement pstmt = null;
		ResultSet rs = null;

		try {
			pstmt = DB.prepareStatement(sqlBalance.toString(), get_TrxName(), true);
			// Parámetros de sqlDoc
			int i = 1;
			
			// Parámetros de sqlBalance
			pstmt.setTimestamp(i++, p_DateTrx_From);

			rs = pstmt.executeQuery();
			if (rs.next()) {
				acumDebit = rs.getBigDecimal("Debit");
				acumCredit = rs.getBigDecimal("Credit");
				// ANTONIO: La cuenta es al reves acumBalance =
				// acumCredit.subtract(acumDebit);
				acumBalance = acumDebit.subtract(acumCredit);
			}

		} catch (SQLException e) {
			throw new Exception("Calculate previous balance error", e);
		}
	}

	private void sqlAppend(String clause, Object value, StringBuffer sql) {
		if (value != null)
			sql.append(clause);
	}

	private int pstmtSetParam(int index, Object value, PreparedStatement pstmt)
			throws SQLException {
		int i = index;
		if (value != null)
			pstmt.setObject(i++, value);
		return i;
	}

	/**
	 * Incorpora las sentencias sql correspondientes a los pedidos no
	 * facturados, ya sea de manera total o parcial, contemplando las
	 * referencias indicadas en las líneas de factura que apuntan hacia las
	 * lineas de pedido, de compra o de venta Para cada linea de pedido, ver
	 * cuantas lineas de factura las referencian (con sus cantidades facturadas
	 * y monto)
	 */
	protected StringBuffer appendOrdersNotInvoiced(int subIndice, int trx_Org_ID)
			throws Exception {
		StringBuffer query = new StringBuffer(
				" SELECT 	o.C_Order_ID, o.DocumentNo, o.DateAcct, o.C_DocType_ID, ")
				.append(" 			coalesce(currencyconvert(o.grandtotal - sum(matches.totalamtinvoiced), o.c_currency_id, ?, ")
				.append(getOrderConversionDateExpression("o"))
				.append(", COALESCE(c_conversiontype_id,0), o.ad_client_id, o.ad_org_id),0) as pendingToInvoiceAmt, o.c_currency_id, o.grandtotal as Amount")
				.append(" FROM ")
				.append(" ( ")
				.append("				SELECT ol.c_orderline_id, ol.linetotalamt, ol.qtyordered, coalesce(sum(il.qtyinvoiced),0) as qtyinvoiced, coalesce(sum(il.linetotalamt),0) as totalamtinvoiced ")
				.append("				FROM C_OrderLine ol ")
				.append("				JOIN C_Order o ON ol.C_Order_ID = o.C_Order_ID ")
				.append("				LEFT JOIN C_InvoiceLine il ON ol.C_OrderLine_ID = il.C_OrderLine_ID ")
				.append("				LEFT JOIN C_Invoice i ON il.C_Invoice_ID = i.C_Invoice_ID ")
				.append("				WHERE ol.AD_Client_ID = ? ")
				.append("				AND o.DocStatus IN ('CO','CL', 'RE', 'VO') ")
				.append("				AND (i.C_Invoice_ID IS NULL OR i.DocStatus IN ('CO','CL', 'RE', 'VO')) ")
				.append(" 				AND o.C_BPartner_ID = ? ");
		sqlAppend("   	AND ? <= o.Dateacct ", p_DateTrx_From, query);
		sqlAppend("   	AND o.Dateacct <= ? ", p_DateTrx_To, query);
		sqlAppend("	AND o.AD_Org_ID = ? ", p_AD_Org_ID, query);
		query.append(
				"  GROUP BY ol.c_orderline_id, ol.linetotalamt, ol.qtyordered ")
				.append("				HAVING sum(il.qtyinvoiced) IS NULL OR ol.qtyordered - sum(il.qtyinvoiced) > 0 ")
				.append(" ) AS matches ")
				.append(" JOIN C_OrderLine ol ON ol.C_OrderLine_ID = matches.C_OrderLine_ID ")
				.append(" JOIN C_Order o ON o.C_Order_ID = ol.C_Order_ID ")
				.append(" GROUP BY o.C_Order_ID, o.DocumentNo, o.C_DocType_ID, o.DateAcct, o.C_Currency_ID, o.C_ConversionType_ID, o.AD_Client_ID, o.AD_Org_ID, o.GrandTotal ")
				.append(" ORDER BY o.C_Order_ID ASC ");

		int i = 1;
		PreparedStatement pstmt = DB.prepareStatement(query.toString(), get_TrxName());

		pstmt.setInt(i++, client_Currency_ID);
		pstmt.setInt(i++, getAD_Client_ID());
		pstmt.setInt(i++, p_C_BPartnerID);
		i = pstmtSetParam(i, p_DateTrx_From, pstmt);
		i = pstmtSetParam(i, p_DateTrx_To, pstmt);
		i = pstmtSetParam(i, p_AD_Org_ID, pstmt);

		ResultSet rs = pstmt.executeQuery();
		StringBuffer usql = new StringBuffer();
		while (rs.next()) {
			subIndice++;
			usql.append(" INSERT INTO T_CUENTACORRIENTE (SUBINDICE, IncludeOpenOrders, ShowDetailedReceiptsPayments, AD_CLIENT_ID, AD_ORG_ID, AD_PINSTANCE_ID, ISO_CODE, AMOUNT, DEBE, HABER, SALDO, NUMEROCOMPROBANTE, C_BPARTNER_ID, ACCOUNTTYPE, DATETRX, C_DOCTYPE_ID, C_INVOICE_ID, C_PAYMENT_ID, C_CASHLINE_ID, Condition, IncludeCreditNotesRequest, C_Currency_ID) "
					+ " VALUES ("
					+ subIndice
					+ ", '"
					+ p_includeOpenOrders_char
					+ "', '"
					+ p_ShowDetailedReceiptsPayments_char
					+ "', "
					+ getAD_Client_ID()
					+ ", "
					+ trx_Org_ID
					+ " , "
					+ getAD_PInstance_ID()
					+ " ,'"
					+ MCurrency.getISO_Code(getCtx(),
							rs.getInt("C_Currency_ID"))
					+ "', "
					+ rs.getBigDecimal("Amount")
					+ ", "
					+ (p_AccountType.equalsIgnoreCase("C") ? BigDecimal.ZERO
							: rs.getBigDecimal("pendingToInvoiceAmt"))
					+ ", "
					+ (p_AccountType.equalsIgnoreCase("C") ? rs
							.getBigDecimal("pendingToInvoiceAmt")
							: BigDecimal.ZERO)
					+ ", "
					+ acumBalance.multiply(new BigDecimal((p_AccountType.equals("C") ? 1 : -1)))
					+ ", '"
					// dREHER Ago 26 - se escapa la comilla simple del DocumentNo para no romper la sintaxis del INSERT
					+ String.valueOf(rs.getString("DocumentNo")).replace("'", "''")
					+ "', "
					+ p_C_BPartnerID
					+ ", '"
					+ p_AccountType
					+ "', '"
					+ rs.getTimestamp("DateAcct")
					+ "', "
					+ rs.getInt("C_DocType_ID") + ", " + " null, null, null"
					+ " , "
					+ "'"+getCondition()+"'"
					+ ", "
					+ "'"+p_includeCreditNoteRequest_char+"'"
					+ ", "
					+ client_Currency_ID
					+ "); ");
		}

		return usql;
	}

	/**
	 * Incorpora las SNCP pendientes a la query, actúan como créditos
	 */
	protected StringBuffer appendSNCP(int subIndice, int trx_Org_ID)
			throws Exception {
		StringBuffer query = new StringBuffer(
				" SELECT 	o.C_Order_ID, o.DocumentNo, o.DateAcct, o.C_DocType_ID, ")
				.append(" 			coalesce(currencyconvert(o.grandtotal, o.c_currency_id, ?, ")
				.append(getOrderConversionDateExpression("o"))
				.append(", COALESCE(c_conversiontype_id,0), o.ad_client_id, o.ad_org_id),0) as grandtotalConverted, o.c_currency_id, o.grandtotal ")
				.append(" FROM c_order o ")
				.append(" JOIN c_doctype dt on dt.c_doctype_id = o.c_doctype_id ")
				.append(" WHERE o.AD_Client_ID = ? ")
				.append(" AND o.DocStatus = 'CO' ") // Solo Pendientes
				.append(" AND o.C_BPartner_ID = ? ")
				.append(" AND dt.doctypekey = '").append(MDocType.DOCTYPE_Solicitud_NC_Proveedor).append("'");
		sqlAppend("   	AND ?::date <= o.Dateacct::date ", p_DateTrx_From, query);
		sqlAppend("   	AND o.Dateacct::date <= ?::date ", p_DateTrx_To, query);
		sqlAppend("		AND o.AD_Org_ID = ? ", p_AD_Org_ID, query);
		if(!getCondition().equals("A")){
			query.append("	AND o.paymentrule = '"+getCondition()+"' ");
		}

		int i = 1;
		PreparedStatement pstmt = DB.prepareStatement(query.toString(), get_TrxName(), true);

		pstmt.setInt(i++, client_Currency_ID);
		pstmt.setInt(i++, getAD_Client_ID());
		pstmt.setInt(i++, p_C_BPartnerID);
		i = pstmtSetParam(i, p_DateTrx_From, pstmt);
		i = pstmtSetParam(i, p_DateTrx_To, pstmt);
		i = pstmtSetParam(i, p_AD_Org_ID, pstmt);

		ResultSet rs = pstmt.executeQuery();
		StringBuffer usql = new StringBuffer();
		BigDecimal creditRequest;
		BigDecimal creditSign = new BigDecimal(credit_signo_isotrx);
		while (rs.next()) {
			subIndice++;
			creditRequest = rs.getBigDecimal("grandtotalConverted").multiply(creditSign);
			acumBalance = acumBalance.subtract(creditRequest);
			usql.append(" INSERT INTO T_CUENTACORRIENTE (SUBINDICE, IncludeOpenOrders, ShowDetailedReceiptsPayments, AD_CLIENT_ID, AD_ORG_ID, AD_PINSTANCE_ID, ISO_CODE, AMOUNT, DEBE, HABER, SALDO, NUMEROCOMPROBANTE, C_BPARTNER_ID, ACCOUNTTYPE, DATETRX, C_DOCTYPE_ID, C_INVOICE_ID, C_PAYMENT_ID, C_CASHLINE_ID, Condition, IncludeCreditNotesRequest, C_Currency_ID) "
					+ " VALUES ("
					+ subIndice
					+ ", '"
					+ p_includeOpenOrders_char
					+ "', '"
					+ p_ShowDetailedReceiptsPayments_char
					+ "', "
					+ getAD_Client_ID()
					+ ", "
					+ trx_Org_ID
					+ " , "
					+ getAD_PInstance_ID()
					+ " ,'"
					+ MCurrency.getISO_Code(getCtx(),
							rs.getInt("C_Currency_ID"))
					+ "', "
					+ rs.getBigDecimal("Grandtotal")
					+ ", "
					+ BigDecimal.ZERO
					+ ", "
					+ creditRequest
					+ ", "
					+ acumBalance.multiply(new BigDecimal((p_AccountType.equals("C") ? 1 : -1)))
					+ ", '"
					// dREHER Ago 26 - se escapa la comilla simple del DocumentNo para no romper la sintaxis del INSERT
					+ String.valueOf(rs.getString("DocumentNo")).replace("'", "''")
					+ "', "
					+ p_C_BPartnerID
					+ ", '"
					+ p_AccountType
					+ "', '"
					+ rs.getTimestamp("DateAcct")
					+ "', "
					+ rs.getInt("C_DocType_ID") + ", " + " null, null, null"
					+ " , "
					+ "'"+getCondition()+"'"
					+ ", "
					+ "'"+p_includeCreditNoteRequest_char+"'"
					+ ", "
					+ client_Currency_ID
					+ "); ");
		}

		return usql;
	}
	
	protected CurrentAccountQuery getCurrentAccountQuery() {
		return currentAccountQuery;
	}

	protected void setCurrentAccountQuery(CurrentAccountQuery currentAccountQuery) {
		this.currentAccountQuery = currentAccountQuery;
	}

	public String getCondition() {
		return condition;
	}

	public void setCondition(String condition) {
		this.condition = condition;
	}

	protected int getDebitSignoIsSOTrx() {
		return p_AccountType.equalsIgnoreCase("C") ? 1 : -1;
	}
	
	protected int getCreditSignoIsSOTrx() {
		return p_AccountType.equalsIgnoreCase("C") ? -1 : 1;
	}
	
	/**
	 * @return construir la clase que contiene encapsulada la consulta de cuenta
	 *         corriente
	 */
	protected CurrentAccountQuery buildCurrentAccountQuery() {
		CurrentAccountQuery caq = new CurrentAccountQuery(getCtx(), p_AD_Org_ID,
				p_C_DocType_ID, p_ShowDetailedReceiptsPayments, p_DateTrx_From,
				p_DateTrx_To, getCondition(), p_C_BPartnerID, p_AccountType);
		caq.setOrgID(p_AD_Org_ID);
		caq.setCurrencyID(client_Currency_ID);
		caq.setDocumentConvertRate(isP_DocumentConvertRate());
		
		return caq;
	}

	protected String getOrderConversionDateExpression(String orderAlias) {
		return isP_DocumentConvertRate()
				? orderAlias + ".DateAcct"
				: getCurrentAccountQuery().getDateToInlineQuery();
	}

	protected Integer getP_AD_Org_ID() {
		return p_AD_Org_ID;
	}

	protected void setP_AD_Org_ID(Integer p_AD_Org_ID) {
		this.p_AD_Org_ID = p_AD_Org_ID;
	}

	protected Integer getP_C_DocType_ID() {
		return p_C_DocType_ID;
	}

	protected void setP_C_DocType_ID(Integer p_C_DocType_ID) {
		this.p_C_DocType_ID = p_C_DocType_ID;
	}

	protected String getP_AccountType() {
		return p_AccountType;
	}

	protected void setP_AccountType(String p_AccountType) {
		this.p_AccountType = p_AccountType;
	}

	protected boolean isP_ShowDetailedReceiptsPayments() {
		return p_ShowDetailedReceiptsPayments;
	}

	protected void setP_ShowDetailedReceiptsPayments(boolean p_ShowDetailedReceiptsPayments) {
		this.p_ShowDetailedReceiptsPayments = p_ShowDetailedReceiptsPayments;
	}

	protected Timestamp getP_DateTrx_From() {
		return p_DateTrx_From;
	}

	protected void setP_DateTrx_From(Timestamp p_DateTrx_From) {
		this.p_DateTrx_From = p_DateTrx_From;
	}

	protected Timestamp getP_DateTrx_To() {
		return p_DateTrx_To;
	}

	protected void setP_DateTrx_To(Timestamp p_DateTrx_To) {
		this.p_DateTrx_To = p_DateTrx_To;
	}

	protected Integer getP_C_BPartnerID() {
		return p_C_BPartnerID;
	}

	protected void setP_C_BPartnerID(Integer p_C_BPartnerID) {
		this.p_C_BPartnerID = p_C_BPartnerID;
	}

	public int getClient_Currency_ID() {
		return client_Currency_ID;
	}

	public void setClient_Currency_ID(int client_Currency_ID) {
		this.client_Currency_ID = client_Currency_ID;
	}

	protected boolean isP_DocumentConvertRate() {
		return p_documentConvertRate;
	}

	protected void setP_DocumentConvertRate(boolean p_documentConvertRate) {
		this.p_documentConvertRate = p_documentConvertRate;
	}
	
}
