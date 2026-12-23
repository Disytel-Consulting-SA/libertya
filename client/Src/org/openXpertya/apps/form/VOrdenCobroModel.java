package org.openXpertya.apps.form;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.Vector;
import java.util.logging.Level;

import org.openXpertya.apps.ProcessCtl;
import org.openXpertya.apps.form.VModelHelper.ResultItem;
import org.openXpertya.cc.CurrentAccountManager;
import org.openXpertya.exchangedif.InvoiceExchangeDif;
import org.openXpertya.model.AllocationGeneratorException;
import org.openXpertya.model.CalloutInvoiceExt;
import org.openXpertya.model.MAllocationHdr;
import org.openXpertya.model.MBPartner;
import org.openXpertya.model.MCashLine;
import org.openXpertya.model.MCurrency;
import org.openXpertya.model.MDiscountConfig;
import org.openXpertya.model.MDiscountSchema;
import org.openXpertya.model.MDocType;
import org.openXpertya.model.MEntidadFinancieraPlan;
import org.openXpertya.model.MInvoice;
import org.openXpertya.model.MInvoiceLine;
import org.openXpertya.model.MInvoicePaySchedule;
import org.openXpertya.model.MLetraComprobante;
import org.openXpertya.model.MOrg;
import org.openXpertya.model.MOrgInfo;
import org.openXpertya.model.MPInstance;
import org.openXpertya.model.MPOS;
import org.openXpertya.model.MPOSJournal;
import org.openXpertya.model.MPOSPaymentMedium;
import org.openXpertya.model.MPayment;
import org.openXpertya.model.MPaymentTerm;
import org.openXpertya.model.MPreference;
import org.openXpertya.model.MRefList;
import org.openXpertya.model.MTax;
import org.openXpertya.model.POCRGenerator.POCRType;
import org.openXpertya.model.RetencionProcessor;
import org.openXpertya.model.X_C_AllocationHdr;
import org.openXpertya.model.X_C_Bank;
import org.openXpertya.model.X_C_Cintolo_Exchange_Dif_Settings;
import org.openXpertya.process.ProcessInfo;
import org.openXpertya.rc.Invoice;
import org.openXpertya.rc.ReciboDeCliente;
import org.openXpertya.util.ASyncProcess;
import org.openXpertya.util.CLogger;
import org.openXpertya.util.DB;
import org.openXpertya.util.DisplayType;
import org.openXpertya.util.Env;
import org.openXpertya.util.Msg;
import org.openXpertya.util.TimeUtil;
import org.openXpertya.util.Util;
import org.openXpertya.util.ValueNamePair;

public class VOrdenCobroModel extends VOrdenPagoModel {

	/** Locale AR activo? */
	public final boolean LOCALE_AR_ACTIVE = CalloutInvoiceExt.ComprobantesFiscalesActivos();
	
	/** Error por defecto de punto de venta */
	public static final String DEFAULT_POS_ERROR_MSG = "CanGetPOSNumberButEmptyCR";
	
	/** Mensaje de error de punto de venta */
	public static String POS_ERROR_MSG = DEFAULT_POS_ERROR_MSG;
	/**
	 * Medios de pago disponibles para selección. Asociación por tipo de medio
	 * de pago.
	 */
	protected Map<String, List<MPOSPaymentMedium>> paymentMediums;
	
	/** Entidades Financieras y sus planes */
	protected Map<Integer, List<MEntidadFinancieraPlan>> entidadFinancieraPlans;
	
	/** Lista de Bancos */
	protected Map<String, String> banks;
	
	/** Recibo de Cliente con el matching de facturas y discount calculators */
	private ReciboDeCliente reciboDeCliente; 
	
	/** Punto de Venta */
	private Integer POS;

	/** Facturas creadas como débito y/o crédito en base a descuentos/recargos */
	private List<MInvoice> customInvoices = new ArrayList<MInvoice>();
	
	/** Débitos custom generados */
	private List<MInvoice> customDebitInvoices = new ArrayList<MInvoice>();
	
	/** Diferencia de cambio por Debito */
	private ArrayList<InvoiceExchangeDif> ExchangeDifDebitInvoices = new ArrayList<InvoiceExchangeDif>();
	
	/**
	 * Asociación entre los créditos custom generados y el medio de pago
	 * correspondiente en el recibo
	 */
	private Map<MInvoice, MedioPago> customCreditInvoices = new HashMap<MInvoice, VOrdenPagoModel.MedioPago>();
	
	
	
	/** Info de la organización actual */
	private MOrgInfo orgInfo;
	
	/** Existe alguna factura vencida? */
	private boolean existsOverdueInvoices = false;
	
	/** ID de caja para efectivo (cajas diarias) */
	private Integer cashID;
	
	private boolean saldoFechaCobro = true;
			
	public VOrdenCobroModel() {
		super();
		getMsgMap().put("TenderType", "CustomerTenderType");
		getMsgMap().put("AdvancedPayment", "AdvancedCustomerPayment");
		getMsgMap().put("Payment","CustomerPayment");
		reciboDeCliente = new ReciboDeCliente(getCtx(),getTrxName());
		setActualizarNrosChequera(false);
		
		String fechaCobro = MPreference.GetCustomPreferenceValue("SaldosFactClienteFechaFact", Env.getAD_Client_ID(getCtx()));
		if(!Util.isEmpty(fechaCobro, true) && fechaCobro.equals("Y")) 
			saldoFechaCobro = false;

	}

	// --------------------------------- CINTOLO START --------------------------------- 
	
	@Override
	public void calculateExchangeDifferenceValues() {
		
		this.exchangeDifference = calculateExchangeDifference();
		this.exchangeDifferencePercent = calculateExchangeDifferencePercent();
		this.exchangeDifferenceLimit = getBPartnerExchangeDifLimit();
		this.exchangeDifferencePercentLimit = getBPartnerExchangeDifPercentLimit();
		
		// dREHER sep 24 si no lo encuentra config en el cliente, lee config general
		if(exchangeDifferenceLimit==null) {
			int x = DB.getSQLValue(trxName, "SELECT C_Cintolo_Exchange_Dif_Settings_ID " +
											" FROM C_Cintolo_Exchange_Dif_Settings " +
											" WHERE IsActive='Y' " +
											" ORDER BY Created DESC ");
			if(x>0) {
				X_C_Cintolo_Exchange_Dif_Settings dcs = new X_C_Cintolo_Exchange_Dif_Settings(Env.getCtx(), x, trxName);
				this.exchangeDifferenceLimit = dcs.getAmount_Limit();
			}
			
		}
		
		// dREHER sep 24 si no lo encuentra config en el cliente, lee config general
		if(exchangeDifferencePercentLimit==null) {
			int x = DB.getSQLValue(trxName, "SELECT C_Cintolo_Exchange_Dif_Settings_ID " +
					" FROM C_Cintolo_Exchange_Dif_Settings " +
					" WHERE IsActive='Y' " +
					" ORDER BY Created DESC ");
			if(x>0) {
				X_C_Cintolo_Exchange_Dif_Settings dcs = new X_C_Cintolo_Exchange_Dif_Settings(Env.getCtx(), x, trxName);
				this.exchangeDifferencePercentLimit = dcs.getPercentage_Limit();
			}

		}
		
		if(exchangeDifferenceLimit==null)
			exchangeDifferenceLimit=Env.ZERO;
		if(exchangeDifferencePercentLimit==null)
			exchangeDifferencePercentLimit=Env.ZERO;
		
		// dREHER presetear diferencia de cambio en el generador de asignaciones
		this.poGenerator.setDiffExchange(exchangeDifference);
		this.poGenerator.setInvoiceExchangeDif(this.ExchangeDifDebitInvoices);
		
	}
	
	@Override
	public void processExchangeDifference() {			
		// Si no hay diferencia de cambio, no se agrega nada al arbol
		if(exchangeDifference.signum() == 0) {
			return;
		}
		
		if(isCintoloEmit && !isCintoloInclude) {
			MedioPago mp = new MedioPagoDifDeCambio();
			mp.setImporte(exchangeDifference);			
			m_mediosPago.add(mp);
		}
	}
	
	// dREHER se calculan las diferencias y se agregan al array de objetos de dif de cambio
	@Override
	public BigDecimal calculateExchangeDifference() {
		BigDecimal dif = new BigDecimal(0);
		
		ExchangeDifDebitInvoices.clear();
		
		if (m_facturas == null) {
			return dif;
		}
		
		for (ResultItem x : m_facturas) {
			if (((ResultItemFactura) x).getManualAmount().compareTo(BigDecimal.ZERO) > 0) {
				int id = ((Integer) ((ResultItemFactura) x).getItem(m_facturasTableModel.getIdColIdx()));
				MInvoice i = new MInvoice(m_ctx, id, trxName); 

				// BigDecimal oldTotalArs = MCurrency.currencyConvert(i.getGrandTotal(), i.getC_Currency_ID(), 118, i.getDateInvoiced(), i.getAD_Org_ID(), m_ctx);
				
				// dREHER
				// Tomar el saldo abierto y NO el monto total del comprobante, ya que cuando se debe abonar
				// solo se puede hacer por un monto menor o igual al saldo abierto de la factura a pagar...
				
				// dREHER sep 24
				// BigDecimal oldTotalArs = MCurrency.currencyConvert(i.getOpenAmt(), i.getC_Currency_ID(), 118, i.getDateInvoiced(), i.getAD_Org_ID(), m_ctx);
				BigDecimal oldTotalArs = (BigDecimal)((ResultItemFactura) x).getItem(((OpenInvoicesCustomerReceiptsTableModel)m_facturasTableModel).getOpenCurrentAmtFecFactColIdx()); // 10 Monto Pendiente ARS a la fecha factura
				if(oldTotalArs==null)
					oldTotalArs = Env.ZERO;
				
				BigDecimal currentTotalArs = (BigDecimal)((ResultItemFactura) x).getItem(m_facturasTableModel.getOpenCurrentAmtColIdx()); // 10 Monto Pendiente ARS a la fecha
				if(currentTotalArs==null)
					currentTotalArs = Env.ZERO;
				
				// OP#8516 Si el recibo tiene tasa de cambio propia, el saldo en moneda de la compania
				// al dia del cobro se calcula con esa tasa y no con la de la tabla
				int facCurrency = (Integer)((ResultItemFactura) x).getItem(m_facturasTableModel.getCurrencyColIdx());
				if (usaTasaComprobante(facCurrency)) {
					BigDecimal openFactura = (BigDecimal)((ResultItemFactura) x).getItem(m_facturasTableModel.getOpenAmtColIdx());
					if (openFactura != null) {
						currentTotalArs = openFactura.multiply(getExchangeRateComprobante())
								.setScale(mCurency.getStdPrecision(), RoundingMode.HALF_UP);
					}
				}
				
				BigDecimal exchangeDif = currentTotalArs.subtract(oldTotalArs);

				// Las columnas son del saldo abierto completo: en un cobro parcial la diferencia
				// corresponde solo a la proporcion que se cobra (A Pagar / Pendiente, en moneda de la factura)
				BigDecimal openAmt = (BigDecimal)((ResultItemFactura) x).getItem(m_facturasTableModel.getOpenAmtColIdx());
				BigDecimal manualAmt = ((ResultItemFactura) x).getManualAmount();
				if(openAmt != null && openAmt.compareTo(Env.ZERO) > 0 && manualAmt.compareTo(openAmt) < 0) {
					exchangeDif = exchangeDif.multiply(manualAmt).divide(openAmt, 2, RoundingMode.HALF_UP);
				}

				dif = dif.add(exchangeDif);

				debug("Saldos abiertos. A la fecha del comprobante: " + i.getDocumentNo() + " TotalARS hoy: " + oldTotalArs + 
						" Al dia de cobro: " + currentTotalArs + 
						" Diferencia: " + exchangeDif, true);
				
				// dREHER aca vamos a agregar los objetos de diferencia de cambio
				ExchangeDifDebitInvoices.add(new InvoiceExchangeDif(i, exchangeDif) );

			}
		}
		
		return dif;
	}
	
	// Calcula total a partir de la lista de objetos de dif de cambio
	public BigDecimal addExchangeDifference() {
		BigDecimal dif = new BigDecimal(0);
		
		if(ExchangeDifDebitInvoices == null)
			return dif;
		
		for(InvoiceExchangeDif dc : ExchangeDifDebitInvoices)
			dif = dif.add(dc.getExchangeDiff());
		
		return dif;
	}
		
	@Override
	public boolean isAdjustmentClause() {
		if (m_facturas != null) {
			for (ResultItem x : m_facturas) {
				if (((ResultItemFactura) x).getManualAmount().compareTo(BigDecimal.ZERO) > 0) {
					int id = ((Integer) ((ResultItemFactura) x).getItem(m_facturasTableModel.getIdColIdx()));
					MInvoice i = new MInvoice(m_ctx,id,trxName); 
					// Moneda extranjera: siempre corresponde evaluar la dif. de cambio.
					// Moneda local: solo si la factura tiene clausula de ajuste.
					boolean isLocalCurrency = i.getC_Currency_ID() == Env.getContextAsInt(m_ctx, "$C_Currency_ID");
					if(!isLocalCurrency || Boolean.TRUE.equals(i.get_Value("Cintolo_Adjustment_Clause"))) {
						return true;
					}
				}
			}
		}
		return false;
	}
	
	@Override
	public BigDecimal getBPartnerExchangeDifLimit() {
		if(C_BPartner_ID <= 0) {
			return Env.ZERO;
		}
		
		MBPartner bp = new MBPartner(m_ctx, C_BPartner_ID, trxName);
		BigDecimal limit = (BigDecimal) bp.get_Value("Cintolo_Amount_Limit");
		
		// TODO: El limite siempre tiene que ser en PESOS
		
		// return (limit != null && limit.compareTo(Env.ZERO) > 0) ? limit : Env.ZERO;
		return limit;
	}
	
	@Override
	public BigDecimal getBPartnerExchangeDifPercentLimit() {
		if(C_BPartner_ID <= 0) {
			return Env.ZERO;
		}
		
		MBPartner bp = new MBPartner(m_ctx, C_BPartner_ID, trxName);
		BigDecimal limit = (BigDecimal) bp.get_Value("Cintolo_Percentage_Limit");
		
		// TODO: El limite siempre tiene que ser en PESOS
		
		// return (limit != null && limit.compareTo(Env.ZERO) > 0) ? limit : Env.ZERO;
		return limit;
	}
	
	/**
	 * OP#8516 Total de la factura en la moneda de la compania: con la tasa propia de la factura si
	 * esta en moneda extranjera y la tiene; si no, con la tabla de tasas a la fecha de la factura.
	 * Nunca devuelve null (sin tasa en la tabla, cero).
	 */
	private BigDecimal getInvoiceTotalBase(MInvoice i) {
		int accountingCurrencyID = Env.getContextAsInt(m_ctx, "$C_Currency_ID");
		Object rate = i.get_Value("Cintolo_Exchange_Rate");
		if (i.getC_Currency_ID() != accountingCurrencyID && rate instanceof BigDecimal && ((BigDecimal) rate).signum() > 0) {
			return i.getGrandTotal().multiply((BigDecimal) rate).setScale(2, RoundingMode.HALF_UP);
		}
		BigDecimal total = MCurrency.currencyConvert(i.getGrandTotal(), i.getC_Currency_ID(), accountingCurrencyID, i.getDateInvoiced(), i.getAD_Org_ID(), m_ctx);
		return total != null ? total : Env.ZERO;
	}
	
	@Override
	public BigDecimal calculateExchangeDifferencePercent() {
		if (exchangeDifference.compareTo(BigDecimal.ZERO) == 0) {
			return BigDecimal.ZERO; 
	    }
		
		BigDecimal totalInvoice = Env.ZERO;
		if (m_facturas != null) {
			for (ResultItem x : m_facturas) {
				if (((ResultItemFactura) x).getManualAmount().compareTo(BigDecimal.ZERO) > 0) {
					int id = ((Integer) ((ResultItemFactura) x).getItem(m_facturasTableModel.getIdColIdx()));
					MInvoice i = new MInvoice(m_ctx,id,trxName); 
					totalInvoice = totalInvoice.add(getInvoiceTotalBase(i));
					//totalInvoice = totalInvoice.add(i.getGrandTotal());
				}
			}
		}
		if (totalInvoice.compareTo(BigDecimal.ZERO) == 0) {
			return BigDecimal.ZERO;
		}
		// Escala explicita: sin ella el cociente toma la escala de la diferencia (2) y el % solo puede ser entero
		return exchangeDifference.multiply(Env.ONEHUNDRED).divide(totalInvoice, 2, RoundingMode.HALF_UP);
	}
	
	/**
	 * Segun definicion funcional R3.1, Emitir viene desactivado solo si la diferencia
	 * de cambio no supera el umbral ni en importe ni en porcentaje; si supera cualquiera
	 * de los dos, se sugiere emitir.
	 */
	@Override
	public boolean shouldEmit() {
		return exchangeDifferenceLimit.compareTo(exchangeDifference.abs()) < 0 ||
				exchangeDifferencePercentLimit.compareTo(exchangeDifferencePercent.abs()) < 0;
	}
	
	
	
	// --------------------------------- CINTOLO END --------------------------------- 
	
	@Override
	protected OpenInvoicesTableModel getInvoicesTableModel(){
		return new OpenInvoicesCustomerReceiptsTableModel();
	}
	
	@Override
	public String getIsSOTrx() {
		return "Y";
	}

	@Override
	protected int getSignoIsSOTrx() {
		return 1;
	}

	@Override
	protected void calculateRetencions() {
		// Para los recibos de clientes, las retenciones no se calculan, 
		// se ingresan manualmente. Aquí no debe realizarse ninguna operación de cálculo.
	}

	@Override
	public String getChequeChequeraSqlValidation() {
		return " C_BankAccount.BankAccountType = 'C' AND C_BankAccount.IsChequesEnCartera = 'Y' AND C_BankAccount.C_Currency_ID = @C_Currency_ID@ ";
	}
	
	public String getRetencionSqlValidation() {
		// Solo esquemas de retenciones sufridas.
		return " C_RetencionSchema.RetencionApplication = 'S' ";
	}

	
	/**
	 * Agrega una retención como medio de cobro.
	 * @param retencionSchemaID Esquema de retención
	 * @param retencionNumber Nro. de la retención
	 * @param amount Monto de la retención
	 * @param retencionDate Fecha de la retención
	 * @throws Exception En caso de que se produzca un error al intentar cargar los datos
	 * del esquema de retención.
	 */
	public void addRetencion(Integer retencionSchemaID, String retencionNumber, BigDecimal amount, Timestamp retencionDate, Integer projectID, Integer campaignID) throws Exception {
		if (retencionSchemaID == null || retencionSchemaID == 0)
			throw new Exception("@FillMandatory@ @C_Withholding_ID@");
		if (retencionNumber == null || retencionNumber.length() == 0)
			throw new Exception("@FillMandatory@ @RetencionNumber@");
		if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0)
			throw new Exception("@NoAmountError@");
		if (retencionDate == null) 
			throw new Exception("@FillMandatory@ @Date@");
		
		RetencionProcessor retProcessor = getGeneratorRetenciones().addRetencion(retencionSchemaID);
		if (retProcessor == null)
			throw new Exception("@SaveRetencionError@");
		
		retProcessor.setDateTrx(retencionDate);
		retProcessor.setAmount(amount);
		retProcessor.setPaymentRule(getPaymentRule());
		retProcessor.setRetencionNumber(retencionNumber);
		retProcessor.setProjectID(projectID == null?0:projectID);
		retProcessor.setCampaignID(campaignID == null?0:campaignID);
		
		addRetencion(retProcessor);
	}
	
	/**
	 * Quita una retención manual de la lista de retenciones.
	 */
	public void removeRetencion(RetencionProcessor processor) {
		getRetenciones().remove(processor);
		updateRemovingRetencion(processor);
	}
	
	
	public void addRetencion(RetencionProcessor processor) {
//		getRetenciones().add(processor);
		updateAddingRetencion(processor);
	}

	/**
	 * Quita un pago adelantado de la lista de retenciones.
	 */
	public void removePagoAdelantado(MedioPagoAdelantado mpa) {
		getMediosPago().remove(mpa);
	}	

	@Override
	protected String getAllocHdrDescriptionMsg() {
		return "@CustomerReceipt@";   
	}

	@Override
	protected String getHdrAllocationType() {
		if (isNormalPayment())
			return MAllocationHdr.ALLOCATIONTYPE_CustomerReceipt;
		else
			return MAllocationHdr.ALLOCATIONTYPE_AdvancedCustomerReceipt;
	}

	@Override
	protected String getCashType() {
		return MCashLine.CASHTYPE_GeneralReceipts;
	}

	@Override
	public String getReportValue() {
		return "CustomerReceipt";
	}

	/**
	 * Inicializa los medios de pago disponibles por tipo de medio de pago
	 */
	public void initPaymentMediums(int currencyID) {		
		// Obtengo los medios de pago
		List<MPOSPaymentMedium> posPaymentMediums = MPOSPaymentMedium
				.getAvailablePaymentMediums(getCtx(), null,
						MPOSPaymentMedium.CONTEXT_POSOnly, true, getTrxName(), currencyID);
		paymentMediums = new HashMap<String, List<MPOSPaymentMedium>>();
		List<MPOSPaymentMedium> mediums = null;
		for (MPOSPaymentMedium mposPaymentMedium : posPaymentMediums) {
			mediums = paymentMediums.get(mposPaymentMedium.getTenderType());
			if(mediums == null){
				mediums = new ArrayList<MPOSPaymentMedium>();
			}
			mediums.add(mposPaymentMedium);
			paymentMediums.put(mposPaymentMedium.getTenderType(), mediums);
		}
	}

	/**
	 * Inicializa los planes de entidades financieras existentes
	 */
	public void initEntidadFinancieraPlans(){
		// Obtengo los planes
		List<MEntidadFinancieraPlan> eFPlans = MEntidadFinancieraPlan
				.getPlansAvailables(getCtx(), null, getTrxName());
		entidadFinancieraPlans = new HashMap<Integer, List<MEntidadFinancieraPlan>>();
		List<MEntidadFinancieraPlan> plans = null;
		for (MEntidadFinancieraPlan mEntidadFinancieraPlan : eFPlans) {
			plans = entidadFinancieraPlans.get(mEntidadFinancieraPlan
					.getM_EntidadFinanciera_ID());
			if(plans == null){
				plans = new ArrayList<MEntidadFinancieraPlan>();
			}
			plans.add(mEntidadFinancieraPlan);
			entidadFinancieraPlans.put(mEntidadFinancieraPlan
					.getM_EntidadFinanciera_ID(), plans);
		}		
	}
	
	/**
	 * Obtengo los medios de pago de un tipo de medio de pago parámetro
	 * 
	 * @param tenderType
	 *            tipo de medio de pago
	 * @return lista de medios de pago del tipo de medio de pago parámetro
	 */
	public List<MPOSPaymentMedium> getPaymentMediums(String tenderType, int currencyID){
		initPaymentMediums(currencyID);
		return paymentMediums.get(tenderType);
	}

	/**
	 * Obtengo los planes de la entidad financiera parámetro
	 * 
	 * @param entidadFinancieraID
	 *            id de la entidad financiera
	 * @return lista de los planes disponibles de la entidad financiera
	 *         parámetro
	 */
	public List<MEntidadFinancieraPlan> getPlans(Integer entidadFinancieraID){
		if(entidadFinancieraPlans == null){
			initEntidadFinancieraPlans();
		}
		return entidadFinancieraPlans.get(entidadFinancieraID);
	}
	
	/**
	 * Inicializo los bancos
	 */
	public void initBanks(){
		ValueNamePair[] bankList = MRefList.getList(MPOSPaymentMedium.BANK_AD_Reference_ID, false);
		banks = new HashMap<String, String>();
		for (int i = 0; i < bankList.length; i++) {
			banks.put(bankList[i].getValue(), bankList[i].getName());
		}
	}
	
	/**
	 * @param value value de la lista de bancos
	 * @return nombre del valor de la lista pasado como parámetro
	 */
	public String getBankName(String value){
		if(banks == null){
			initBanks();
		}
		return banks.get(value);
	}
	
	
	/**
	 * Agrego la tarjeta de crédito como medio de pago
	 * @param paymentMedium 
	 * @param plan
	 * @param creditCardNo
	 * @param couponNo
	 * @param amt
	 * @param bank
	 */
	public void addCreditCard(MPOSPaymentMedium paymentMedium,
			MEntidadFinancieraPlan plan, String creditCardNo, String couponNo,
			BigDecimal amt, String bank, int cuotasCount, BigDecimal cuotaAmt,
			Integer campaignID, Integer projectID, Integer monedaOriginalID,
			String couponBatchNo) throws Exception {
		// Validaciones iniciales
		if (amt == null || amt.compareTo(BigDecimal.ZERO) <= 0)
			throw new Exception("@NoAmountError@");
		if(paymentMedium == null)
			throw new Exception("@FillMandatory@ @ReceiptMedium@");
		if(plan == null)
			throw new Exception("@FillMandatory@ @M_EntidadFinancieraPlan_ID@");
		if(bank == null)
			throw new Exception("@FillMandatory@ @C_Bank_ID@");
		MedioPagoTarjetaCredito tarjetaCredito = new MedioPagoTarjetaCredito();
		tarjetaCredito.setCouponNo(couponNo);
		tarjetaCredito.setCreditCardNo(creditCardNo);
		tarjetaCredito.setPaymentMedium(paymentMedium);
		tarjetaCredito.setEntidadFinancieraPlan(plan);
		tarjetaCredito.setImporte(amt);
		tarjetaCredito.setCuotasCount(cuotasCount);
		tarjetaCredito.setCuotaAmt(cuotaAmt);
		tarjetaCredito.setCampaign(campaignID == null?0:campaignID);
		tarjetaCredito.setProject(projectID == null?0:projectID);
		tarjetaCredito.setSOTrx(true);
		tarjetaCredito.setBank(bank);
		tarjetaCredito.setDiscountSchemaToApply(getCurrentGeneralDiscount());
		tarjetaCredito.setAccountName(getBPartner().getName());
		tarjetaCredito.setMonedaOriginalID(monedaOriginalID);
		tarjetaCredito.setCouponBatchNo(couponBatchNo);
		addMedioPago(tarjetaCredito);
	}

	/**
	 * Agrega un cheque como medio de pago al árbol
	 * 
	 * @param paymentMedium
	 * @param chequeraID
	 * @param checkNo
	 * @param amount
	 * @param fechaEmi
	 * @param fechaPago
	 * @param chequeALaOrden
	 * @param bankName
	 * @param CUITLibrador
	 * @param checkDescription
	 * @throws Exception
	 */
	public void addCheck(MPOSPaymentMedium paymentMedium, Integer chequeraID,
			String checkNo, BigDecimal amount, Timestamp fechaEmi,
			Timestamp fechaPago, String chequeALaOrden, String bankName,
			String CUITLibrador, String checkDescription, Integer campaignID, 
			Integer projectID, Integer monedaOriginalID, Integer bankID) throws Exception {
		// Validaciones iniciales
		if(Util.isEmpty(chequeraID, true))
			throw new Exception("@FillMandatory@ @C_BankAccount_ID@");
		if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0)
			throw new Exception("@NoAmountError@");
		if(paymentMedium == null)
			throw new Exception("@FillMandatory@ @ReceiptMedium@");
		if (fechaEmi == null)
			throw new Exception("@FillMandatory@ @EmittingDate@");
		if (fechaPago == null)
			throw new Exception("@FillMandatory@ @PayDate@");
		if (fechaPago.compareTo(fechaEmi) < 0) 
			throw new Exception(getMsg("InvalidCheckDueDate"));
		if (fechaPago.compareTo(getFechaPagoCheque(fechaEmi, paymentMedium)) > 0){
			Date maxDueDate = getFechaPagoCheque(fechaEmi, paymentMedium);
			throw new Exception(getMsg("InvalidCheckDueDateError")
					+ ": "
					+ DisplayType.getDateFormat(DisplayType.Date).format(
							maxDueDate));
		}
		if (checkNo.trim().equals(""))
			throw new Exception("@FillMandatory@ @CheckNo@");
		MedioPagoCheque cheque = new MedioPagoCheque(chequeraID, checkNo,
				amount, fechaEmi, fechaPago, chequeALaOrden);
		cheque.setPaymentMedium(paymentMedium);
		cheque.banco = bankName;
		cheque.bancoID = bankID;
		cheque.cuitLibrador = CUITLibrador;
		cheque.descripcion = checkDescription;
		cheque.setCampaign(campaignID == null?0:campaignID);
		cheque.setProject(projectID == null?0:projectID);
		cheque.setSOTrx(true);
		cheque.setDiscountSchemaToApply(getCurrentGeneralDiscount());
		cheque.setMonedaOriginalID(monedaOriginalID);
		addMedioPago(cheque);
	}
	
	
	@Override
	protected void addCustomPaymentInfo(MPayment pay, MedioPago mp){
		if(mp.getTipoMP().equals(MedioPago.TIPOMEDIOPAGO_DIFDECAMBIO)) {
			return; 
		}
		
		// Si es tarjeta de crédito agrego la info necesaria
		if(mp.getTipoMP().equals(MedioPago.TIPOMEDIOPAGO_TARJETACREDITO)){
			MedioPagoTarjetaCredito tarjeta = (MedioPagoTarjetaCredito)mp;
			pay.setTenderType(MPayment.TENDERTYPE_CreditCard);
			pay.setTrxType(MPayment.TRXTYPE_CreditPayment);
			pay.setCouponNumber(tarjeta.getCouponNo());
			pay.setCreditCardNumber(tarjeta.getCreditCardNo());
			pay.setCreditCardType(tarjeta.getCreditCardType());
			pay.setA_Bank(tarjeta.getBank());
			pay.setA_Name(tarjeta.getAccountName());
			pay.setC_Project_ID(tarjeta.getProject() == null?0:tarjeta.getProject());
			pay.setC_Campaign_ID(tarjeta.getCampaign() == null?0:tarjeta.getCampaign());
			pay.setM_EntidadFinancieraPlan_ID(tarjeta.getEntidadFinancieraPlan().getID());
			pay.setCouponBatchNumber(tarjeta.getCouponBatchNo());
			tarjeta.setPayment(pay);
		}
		pay.setC_POSPaymentMedium_ID(mp.getPaymentMedium().getID());
	}
	
	@Override
	protected void addCustomCashLineInfo(MCashLine cashLine, MedioPago mp){
		cashLine.setC_POSPaymentMedium_ID(mp.getPaymentMedium().getID());		
	}
	
	
	/** Actualiza el modelo de la tabla de facturas
	 * 
	 * Tambien setea en cero los montos ingresados de cada factura. 
	 *
	 */
	public void actualizarFacturas() {
		
		int i = 1;
		
		if (m_facturas == null) {
			m_facturas = new Vector<ResultItem>();
			m_facturasTableModel.setResultItem(m_facturas);
		}
		m_facturas.clear();
		
				
		if ((!m_esPagoNormal) || (m_fechaFacturas == null || C_BPartner_ID == 0)) {
			
			// Si es pago adelantado, no muestra ninguna factura.
			
			actualizarTasaComprobanteDefault(); // OP#8516
			m_facturasTableModel.fireChanged(false);
			return;
		}
		
		// dREHER si se esta editando la fecha, puede dar null, esperar a refrescar cuando sea una fecha valida
		if(m_fechaTrx==null)
			return;

		// paymenttermduedate
		
		
		SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
		String formattedFechaFacturas = dateFormat.format(m_fechaFacturas);
		
		StringBuffer sql = new StringBuffer();
		// CINTOLO. Se actualiza la Query para que incluya la dif de cambio en facturas en ARS con Clausula de Ajuste
 		sql.append("SELECT c_invoice_id, c_invoicepayschedule_id, orgname, documentno");
		if (isSetDescriptionPreference())
			sql.append(",COALESCE(description,'')");
		sql.append(", dateinvoiced, duedate, currencyIso, grandTotal, openTotal, COALESCE(convertedamt,0.00) AS convertedamt, COALESCE(openamt,0.00) AS openamt, isexchange, C_Currency_ID, paymentrule,\n");
		sql.append("0.00 as descuento,");
		sql.append("COALESCE(convertedamtfecfact,0.00) AS convertedamtfecfact, COALESCE(openamtfecfact,0.00) AS openamtfecfact, \n");
		sql.append("MAX(COALESCE(exchangeRate,0)) as exchangeRate, MAX(COALESCE(c_conversiontype_id,0)) AS c_conversiontype_id, MAX(ad_client_id) AS ad_client_id, MAX(ad_org_id) AS ad_org_id \n");
		sql.append("  FROM \n");
		sql.append("  (SELECT i.C_Invoice_ID, i.C_InvoicePaySchedule_ID, org.name as orgname, i.DocumentNo, i.description, dateinvoiced, coalesce(i.duedate,dateinvoiced) as DueDate, cu.iso_code as currencyIso, i.grandTotal, invoiceOpen(i.C_Invoice_ID, COALESCE(i.C_InvoicePaySchedule_ID, 0)) as openTotal, \n"); // ips.duedate
		sql.append(" CASE WHEN (i.Cintolo_Adjustment_Clause = 'Y' AND cu.iso_code = 'ARS' AND i.Cintolo_Exchange_Rate IS NOT NULL AND i.Cintolo_Adjustment_Clause_Currency IS NOT NULL) \n");
		sql.append("	THEN abs(currencyConvert( i.grandtotal / i.Cintolo_Exchange_Rate, i.Cintolo_Adjustment_Clause_Currency, " + C_Currency_ID + " , '"+ m_fechaTrx + "'::date, NULL, i.AD_Client_ID, i.AD_Org_ID)) \n");
		sql.append("	ELSE abs(currencyConvert( i.GrandTotal, i.C_Currency_ID, " + C_Currency_ID + " , '" + m_fechaTrx + "'::date, NULL, i.AD_Client_ID, i.AD_Org_ID)) \n");
		sql.append(" END AS ConvertedAmt, isexchange, \n");	
		sql.append(" COALESCE(i.C_ConversionType_ID,0) AS c_conversiontype_id, i.AD_Client_ID AS ad_client_id, i.AD_Org_ID AS ad_org_id, \n");
		sql.append(" CASE WHEN (i.Cintolo_Adjustment_Clause = 'Y' AND cu.iso_code = 'ARS' AND i.Cintolo_Exchange_Rate IS NOT NULL AND i.Cintolo_Adjustment_Clause_Currency IS NOT NULL) \n");
		sql.append(" 	THEN currencyConvert( invoiceOpen(i.C_Invoice_ID, COALESCE(i.C_InvoicePaySchedule_ID, 0)) / i.Cintolo_Exchange_Rate, i.Cintolo_Adjustment_Clause_Currency , "+ C_Currency_ID +", '" + m_fechaTrx + "'::date, NULL, i.AD_Client_ID, i.AD_Org_ID) \n");
		sql.append(" 	ELSE currencyConvert( invoiceOpen(i.C_Invoice_ID, COALESCE(i.C_InvoicePaySchedule_ID, 0)), i.C_Currency_ID, "+ C_Currency_ID +", '" + m_fechaTrx + "'::date, NULL, i.AD_Client_ID, i.AD_Org_ID) \n");
		sql.append(" END AS openAmt, i.C_Currency_ID, i.paymentrule, \n");
		
		// dREHER a fecha factura
		sql.append(" CASE WHEN (i.Cintolo_Adjustment_Clause = 'Y' AND cu.iso_code = 'ARS' AND i.Cintolo_Exchange_Rate IS NOT NULL AND i.Cintolo_Adjustment_Clause_Currency IS NOT NULL) \n");
		// Factura en pesos con clausula: a fecha de factura vale su propio importe en pesos (el facturado a su tasa)
		sql.append("	THEN abs(currencyConvert( i.grandtotal, i.C_Currency_ID, " + C_Currency_ID + " , i.dateInvoiced::date, NULL, i.AD_Client_ID, i.AD_Org_ID)) \n");
		sql.append("	ELSE \n ");
		sql.append("        CASE WHEN COALESCE(i.Cintolo_Exchange_Rate,0)>0 AND i.C_Currency_ID <> " + Env.getContextAsInt(Env.getCtx(), "$C_Currency_ID") + " THEN \n ");
		sql.append(" 			      ROUND(i.GrandTotal * i.Cintolo_Exchange_Rate, 2) \n ");
		sql.append("             ELSE abs(currencyConvert( i.GrandTotal, i.C_Currency_ID, " + C_Currency_ID + " , i.dateinvoiced::date, NULL, i.AD_Client_ID, i.AD_Org_ID)) \n");
		sql.append("        END \n");
		sql.append(" END AS ConvertedAmtFecFact,");
		sql.append(" CASE WHEN (i.Cintolo_Adjustment_Clause = 'Y' AND cu.iso_code = 'ARS' AND i.Cintolo_Exchange_Rate IS NOT NULL AND i.Cintolo_Adjustment_Clause_Currency IS NOT NULL) \n");
		sql.append(" 	THEN currencyConvert( invoiceOpen(i.C_Invoice_ID, COALESCE(i.C_InvoicePaySchedule_ID, 0)), i.C_Currency_ID, "+ C_Currency_ID +", i.dateInvoiced::date, NULL, i.AD_Client_ID, i.AD_Org_ID) \n");
		sql.append(" 	ELSE \n ");
		sql.append("        CASE WHEN COALESCE(i.Cintolo_Exchange_Rate,0)>0 AND i.C_Currency_ID <> " + Env.getContextAsInt(Env.getCtx(), "$C_Currency_ID") + " THEN \n "); 
		sql.append("        	 ROUND(invoiceOpen(i.C_Invoice_ID, COALESCE(i.C_InvoicePaySchedule_ID, 0)) * i.Cintolo_Exchange_Rate,2) \n"  );
		sql.append("    	     ELSE currencyConvert( invoiceOpen(i.C_Invoice_ID, COALESCE(i.C_InvoicePaySchedule_ID, 0)), i.C_Currency_ID, "+ C_Currency_ID +", i.dateInvoiced::date, NULL, i.AD_Client_ID, i.AD_Org_ID) \n");
		sql.append("        END \n");
		sql.append(" END AS openAmtFecFact, \n");
		
		// La tasa de la factura solo aplica en moneda extranjera o con clausula de ajuste; en pesos sin clausula se ignora
		sql.append( "CASE WHEN i.C_Currency_ID <> " + Env.getContextAsInt(Env.getCtx(), "$C_Currency_ID") + " OR i.Cintolo_Adjustment_Clause = 'Y' THEN COALESCE(i.Cintolo_Exchange_Rate,0) ELSE 0 END AS exchangeRate \n"); // dREHER
		
		sql.append("  FROM c_invoice_v AS i \n");
		sql.append("  LEFT JOIN ad_org org ON (org.ad_org_id=i.ad_org_id) \n");
		sql.append("  LEFT JOIN c_invoicepayschedule AS ips ON (i.c_invoicepayschedule_id=ips.c_invoicepayschedule_id) \n");
		sql.append("  INNER JOIN C_DocType AS dt ON (dt.C_DocType_ID=i.C_DocType_ID) \n");
		sql.append("  LEFT JOIN C_Currency cu ON (cu.C_Currency_ID=i.C_Currency_ID) \n");
		sql.append("  WHERE i.IsActive = 'Y' AND i.DocStatus IN ('CO', 'CL') \n");
		//sql.append("    AND i.IsSOTRx = '" + getIsSOTrx() + "' ");
		sql.append("    AND GrandTotal <> 0.0 \n");
		sql.append("    AND C_BPartner_ID = " + C_BPartner_ID + " \n");
		sql.append("    AND dt.signo_issotrx = " + getSignoIsSOTrx() + " \n");
		
		if (AD_Org_ID != 0) 
			sql.append("  AND i.ad_org_id = " + AD_Org_ID + " " + " \n");
		
		sql.append(" AND i.paymentRule = '").append(getPaymentRule()).append("' " + " \n");
		
		sql.append(" AND i.ispaid = 'N' " + " \n");
		sql.append("  ) as openInvoices " + " \n");
		sql.append(" GROUP BY c_invoice_id, c_invoicepayschedule_id, orgname, documentno, description, currencyIso, grandTotal, openTotal, dateinvoiced, duedate, convertedamt, openamt, isexchange, C_Currency_ID, paymentrule, convertedamtfecfact, openamtfecfact " + " \n");
		sql.append(" HAVING opentotal > 0.0 " + " \n");
		// Si agrupa no se puede filtrar por fecha de vencimiento, se deben traer todas
		if (!m_allInvoices && !getBPartner().isGroupInvoices())
			sql.append("  AND ( duedate IS NULL OR duedate <= ? ) " + " \n");
	
		sql.append(" ORDER BY DueDate" + " \n");
		
		PreparedStatement ps = null; 
		ResultSet rs = null;
		
		// dREHER Controlar que haya tasas de conversion correctamente configuradas
		boolean isError = false;
		
		try {
			log.fine("sql Cobro FC= " + sql.toString());
			ps = DB.prepareStatement(sql.toString(),trxName,true);
			
			// dREHER controlar si debe pasarse el parametro fecha a la consulta
			if (!m_allInvoices && !getBPartner().isGroupInvoices())
				ps.setTimestamp(1, m_fechaTrx);
			
			rs = ps.executeQuery();
			
			//int ultimaFactura = -1;
			while (rs.next()) {
				
				ResultItemFactura rif = new ResultItemFactura(rs);
				
				// Actualizar el campo total fc a fecha hoy y open fc a fecha hoy
				// dREHER sep 24
				updateTotalesFecHoyInfo(rif);
				
				// Actualizar el descuento/recargo del esquema de vencimientos
				updatePaymentTermInfo(rif);
				
				// Actualizar el campoIsExchange
				updateIsExchangeInfo(rif);
				
				// Actualizar el campo total fc a fecha fc y open fc a fecha fc
				// dREHER sep 24
				updateTotalesFecFactInfo(rif);
				
				// dREHER sep 24
				rif.setExchangeRate(rs.getBigDecimal("exchangeRate"));
				rif.setConversionTypeID(rs.getInt("c_conversiontype_id"));
				rif.setAdClientID(rs.getInt("ad_client_id"));
				rif.setAdOrgID(rs.getInt("ad_org_id"));
				rif.setDateInvoiced(rs.getTimestamp("dateinvoiced"));
				
				m_facturas.add(rif);
			}
			
		} catch (Exception e) {
			log.log(Level.SEVERE, "Error en actualizarFacturas. ", e);
		}
		finally {
			try {
				if (rs!=null)
					rs.close();
				if (ps!=null)
					ps.close();
			}
			catch (Exception e) {
				log.log(Level.SEVERE, "", e);	
			}
		}
		
		applyBPartnerDiscount();
		actualizarTasaComprobanteDefault(); // OP#8516
		m_facturasTableModel.fireChanged(false);
		
	}
	
	/**
	 * Subclasificación del tablemodel de ordenes de pago para adaptar nueva
	 * lógica de descuentos/recargos de esquemas de vencimiento
	 * 
	 * @author Equipo de Desarrollo Libertya - Matías Cap
	 */
	public class OpenInvoicesCustomerReceiptsTableModel extends OpenInvoicesTableModel {
		private boolean allowManualAmtEditable = true;
		public OpenInvoicesCustomerReceiptsTableModel() {
			super();
			
    		columnNames = new Vector<String>();

            columnNames.add( "#$#" + Msg.getElement( Env.getCtx(),"C_Invoice_ID" ));
            columnNames.add( "#$#" + Msg.getElement( Env.getCtx(),"C_InvoicePaySchedule_ID" ));
            columnNames.add( "#$#" + Msg.translate( Env.getCtx(),"AD_Org_ID" ));
            columnNames.add( Util.isEmpty(Msg.getElement( Env.getCtx(),"Document"),true)?"Documento":Msg.getElement( Env.getCtx(),"Documento"));
            if (isSetDescriptionPreference())
            	columnNames.add(Msg.translate(Env.getCtx(), "Description"));
            columnNames.add( Msg.getElement( Env.getCtx(),"Fecha" ));
            columnNames.add( Msg.translate( Env.getCtx(),"Venc." ));
            columnNames.add( Msg.translate( Env.getCtx(),"Mon." ));
            columnNames.add( Msg.translate( Env.getCtx(),"GrandTotal" ));
            columnNames.add( Msg.translate( Env.getCtx(),"Pend." ));
            columnNames.add( Msg.translate( Env.getCtx(),"GrandTotal" ).concat(".").concat(mCurency.getISO_Code()));
            columnNames.add( Msg.translate( Env.getCtx(),"Pend." ).concat("").concat(mCurency.getISO_Code()));
            
            columnNames.add("#$#" +  Msg.translate( Env.getCtx(),"IsExchange" ));
            columnNames.add("#$#" +  Msg.translate( Env.getCtx(),"C_Currency_ID" ));
            columnNames.add("#$#" +  Msg.translate( Env.getCtx(),"PaymentRule" ));
            columnNames.add( Msg.translate( Env.getCtx(),"DiscountSurchargeDue" ));
            
            // dREHER a fec factura
            columnNames.add( Msg.translate( Env.getCtx(),"Total F." ).concat("").concat(mCurency.getISO_Code()));
            columnNames.add( Msg.translate( Env.getCtx(),"Pend.F." ).concat("").concat(mCurency.getISO_Code()));
            
            // La columna toPay permite ingresar el monto en la moneda de la factura
            columnNames.add( Msg.translate( Env.getCtx(),"ToPay" ));
            // La columna toPayCurrency permite ingresar el monto en la moneda de la Compañia
            columnNames.add( Msg.translate( Env.getCtx(),"ToPay" ).concat(" ").concat(mCurency.getISO_Code()));
		}

		public int getOpenAmtColIdx() {
            if (isSetDescriptionPreference())
            	return 9;
            return 8;
		}
		
		public int getIsExchangeColIdx() {
            if (isSetDescriptionPreference())
            	return 12;
            return 11;
		}
		
		public int getCurrencyColIdx() {
            if (isSetDescriptionPreference())
            	return 13;
            return 12;
		}
		
		public int getDescuentoColIdx() {
            if (isSetDescriptionPreference())
            	return 15;
            return 14;
		}
		
		public int getCurrencySimbolColIdx() {
            if (isSetDescriptionPreference())
            	return 7;
            return 6;
		}
		
		public int getDocumentColIdx() {
           return 3;
		}
		
		public int getDescriptionColIdx() {
			if (isSetDescriptionPreference())
            	return 4;
            return -1;
		}
		
		public int getPaymentRuleColIdx() {
            if (isSetDescriptionPreference())
            	return 14;
            return 13;
		}
		
		public int getOpenCurrentAmtColIdx() {
            if (isSetDescriptionPreference())
            	return 11;
            return 10;
		}
		
		public int getTotalCurrentAmtFecFactColIdx() {
            if (isSetDescriptionPreference())
            	return 16;
            return 15;
		}
		
		public int getOpenCurrentAmtFecFactColIdx() {
            if (isSetDescriptionPreference())
            	return 17;
            return 16;
		}
		
		public int getIdColIdx() {
			return 0;
		}
		
		public int getInvoicePayScheduleColIdx() {
			return 1;
		}
		
		public int getDueDateColIdx() {
            if (isSetDescriptionPreference())
            	return 6;
            return 5;
		}
		
		public int getDateInvoicedColIdx() {
            if (isSetDescriptionPreference())
            	return 5;
            return 4;
		}
		
		@Override
		public boolean isCellEditable(int row, int column) {
			if (column < getColumnCount() - 2) // dREHER
				return false;  // super.isCellEditable(row, column);
			
			boolean editable = false;
			// Si es toPay o toPayCurrency se marca la columna como editable
			if ( ((column == getColumnCount() - 1) || (column == getColumnCount() - 2)) && (isAllowManualAmtEditable()) ){
				editable = true;
			}
			return editable;
		}
		
		@Override
		public Object getValueAt(int row, int column) {
			// OP#8516 Con tasa propia del recibo, el total y el pendiente en moneda de la compania de las facturas
			// en moneda extranjera se muestran con esa tasa (no dependen de que exista tasa en la tabla para la fecha)
			if (column == getOpenAmtColIdx() + 1 || column == getOpenCurrentAmtColIdx()) {
				ResultItemFactura rif = (ResultItemFactura) item.get(row);
				Object cur = rif.getItem(getCurrencyColIdx());
				if (cur instanceof Integer && usaTasaComprobante((Integer) cur)) {
					Object base = rif.getItem(column == getOpenAmtColIdx() + 1 ? getOpenAmtColIdx() - 1 : getOpenAmtColIdx());
					if (base instanceof BigDecimal) {
						return ((BigDecimal) base).multiply(getExchangeRateComprobante()).setScale(mCurency.getStdPrecision(), RoundingMode.HALF_UP);
					}
				}
			}
			if (column < getDescuentoColIdx()) // getColumnCount() - 4) sep 24 
				return super.getValueAt(row, column);
			
			BigDecimal value = null;
			// Si es toPayCurrency
			if(column == getColumnCount()-1){
				value = ((ResultItemFactura) item.get(row)).getManualAmtClientCurrency();
			}
			// Si es toPay
			else if(column == columnNames.size()-2){
				value = ((ResultItemFactura) item.get(row)).getManualAmount();
			}
			// HACK: Para descuento/recargo de esquema de vencimientos
			else if(column == getDescuentoColIdx()){
				value = ((ResultItemFactura) item.get(row)).getPaymentTermDiscount();
				if(value.compareTo(BigDecimal.ZERO) != 0){
					value = value.negate();
				}
			}
			// HACK: Para columna is exchange
			else if(column == getIsExchangeColIdx()){
				return ((ResultItemFactura) item.get(row)).getIsexchange();
			}
			
			// HACK: columna total ars fecha factura
			else if(column == getTotalCurrentAmtFecFactColIdx()){
				value = ((ResultItemFactura) item.get(row)).getTotalCurrentAmtFecFact();
			}
			
			// HACK: columna pend ars fecha factura
			else if(column == getOpenCurrentAmtFecFactColIdx()){
				value = ((ResultItemFactura) item.get(row)).getOpenCurrentAmtFecFact();
			}
			
			return value; 
		}
		
		@Override
		public void setValueAt(Object arg0, int row, int column) {
			if (column < getDescuentoColIdx()) // getColumnCount() - 4)
				super.setValueAt(arg0, row, column);
			
			// Si es toPayCurrency
			if(column == getColumnCount()-1){
				((ResultItemFactura) item.get(row)).setManualAmtClientCurrency((BigDecimal)arg0);				
			}
			// Si es toPay
			else if(column == columnNames.size()-2){
				((ResultItemFactura) item.get(row)).setManualAmount((BigDecimal)arg0);
			}
			// HACK: Para descuento/recargo de esquema de vencimientos
			else if(column == getDescuentoColIdx()){
				((ResultItemFactura) item.get(row)).setPaymentTermDiscount((BigDecimal)arg0);
			}
			// HACK: Para columna is exchange
			else if(column == getIsExchangeColIdx()){
				((ResultItemFactura) item.get(row)).setIsexchange(arg0.toString());
			}
			
			// HACK: columna total ars fecha factura
			else if(column == getTotalCurrentAmtFecFactColIdx()){
				((ResultItemFactura) item.get(row)).setTotalCurrentAmtFecFact((BigDecimal)arg0);
			}
						
			// HACK: columna pend ars fecha factura
			else if(column == getOpenCurrentAmtFecFactColIdx()){
				((ResultItemFactura) item.get(row)).setOpenCurrentAmtFecFact((BigDecimal)arg0);
			}
			
			fireTableCellUpdated(row, column);
		}
		
		@Override
		public Class<?> getColumnClass(int columnIndex) {

			// Para columna is exchange
			if (columnIndex == getIsExchangeColIdx()){
				return String.class;
			} else if (columnIndex == getDocumentColIdx()){
				return String.class;
			} else if (columnIndex == getDescriptionColIdx()){
				return String.class;
			} else if (columnIndex == getDueDateColIdx()){
				return Date.class;
			} else if (columnIndex == getDateInvoicedColIdx()){
				return Timestamp.class;
			}else if (columnIndex == getDueDateColIdx()){
				return Timestamp.class;
			}else if (columnIndex == getPaymentRuleColIdx()){
				return String.class;
			}else if (columnIndex == getCurrencySimbolColIdx()){
				return String.class;
			}else if (columnIndex == getCurrencyColIdx() || columnIndex == getIdColIdx() || columnIndex == getInvoicePayScheduleColIdx()){
				return Integer.class;
			}else{
				return BigDecimal.class; // Para columnas toPayCurrency, toPay y paymentTermDiscount
			}
			
		}

		public void setAllowManualAmtEditable(boolean allowManualAmtEditable) {
			this.allowManualAmtEditable = allowManualAmtEditable;
		}

		public boolean isAllowManualAmtEditable() {
			return allowManualAmtEditable;
		}
	}

	
	private boolean isSetDescriptionPreference() {
		String sql = "SELECT COUNT(AD_Preference_ID) FROM ad_preference WHERE attribute = 'DescriptionRC' AND isActive = 'Y'";
		return (DB.getSQLValue(getTrxName(), sql)>0);
	}


	/**
	 * Actualización del descuento/recargo de las facturas
	 * 
	 * @param rif
	 *            ítem de factura de la tabla, factura o cuota
	 */
	protected void updatePaymentTermInfo(ResultItemFactura rif){
		// ID de factura
		int invoiceID = (Integer) rif.getItem(m_facturasTableModel
				.getIdColIdx());
		// ID de esquema de pago de factura
		Integer invoicePayScheduleID = (Integer) rif.getItem(m_facturasTableModel
				.getInvoicePayScheduleColIdx());
		// Fecha de Facturación 
		Timestamp dateInvoiced = (Timestamp) rif
				.getItem(((OpenInvoicesCustomerReceiptsTableModel) m_facturasTableModel)
						.getDateInvoicedColIdx());
		// Fecha de vencimiento
		Timestamp dueDate = (Timestamp) rif.getItem(m_facturasTableModel
				.getDueDateColIdx());
		// Open Amt que servirá de base para el cálculo de descuento/recargo a
		// aplicar
		BigDecimal openAmt = (BigDecimal) rif.getItem(m_facturasTableModel
				.getOpenCurrentAmtColIdx()); 
		// ID de esquema de vencimientos de la factura
		int paymentTermID = DB
				.getSQLValue(
						getTrxName(),
						"SELECT c_paymentterm_id FROM c_invoice WHERE c_invoice_id = ?",
						invoiceID);
		// Obtener el esquema de vencimientos
		MPaymentTerm paymentTerm = new MPaymentTerm(getCtx(), paymentTermID,
				getTrxName());
		// Obtengo el esquema de pago de la factura
		MInvoicePaySchedule ips = null;
		if(!Util.isEmpty(invoicePayScheduleID, true)){
			ips = new MInvoicePaySchedule(getCtx(), invoicePayScheduleID,
					getTrxName());
		}
		// Obtengo el descuento y lo seteo dentro del Result Item
		BigDecimal discount = paymentTerm.getDiscount(ips, dateInvoiced,
				dueDate, new Timestamp(System.currentTimeMillis()), openAmt);
		rif.setPaymentTermDiscount(discount);
		rif.setToPayWithPaymentTerm(reciboDeCliente.isApplyPaymentTerm());
	}
	
	protected void updateIsExchangeInfo(ResultItemFactura rif){
		// Obtengo el valor del campo isExchange y lo seteo dentro del Result Item
		rif.setIsexchange((String) rif.getItem(((OpenInvoicesCustomerReceiptsTableModel) m_facturasTableModel).getIsExchangeColIdx()));
	}
	
	// dREHER sep 24 totales a fec hoy 
	protected void updateTotalesFecHoyInfo(ResultItemFactura rif) {

		BigDecimal totalFC = (BigDecimal)rif.getItem(((OpenInvoicesCustomerReceiptsTableModel) m_facturasTableModel).getOpenAmtColIdx());
		System.out.println("Pend hoy= " + totalFC);
		// rif.set
			
	}
	
	// dREHER sep 24 totales a fec factura 
	protected void updateTotalesFecFactInfo(ResultItemFactura rif) {

		BigDecimal totalFC = (BigDecimal)rif.getItem(((OpenInvoicesCustomerReceiptsTableModel) m_facturasTableModel).getTotalCurrentAmtFecFactColIdx());
		rif.setTotalCurrentAmtFecFact(totalFC);
		
		totalFC = (BigDecimal)rif.getItem(((OpenInvoicesCustomerReceiptsTableModel) m_facturasTableModel).getOpenCurrentAmtFecFactColIdx());
		rif.setOpenCurrentAmtFecFact(totalFC);
		
	}

	
	@Override
	public void updateBPartner(Integer bPartnerID){
		super.updateBPartner(bPartnerID);
		// Actualizo el descuento
		reciboDeCliente.updateBPartner(bPartnerID);
	}

	/**
	 * Determino si existen facturas vencidas a partir de la fecha de
	 * vencimiento parámetro
	 * 
	 * @param dueDate
	 *            fecha de vencimiento de una factura o cuota
	 */
	protected void setIsOverdueInvoice(Timestamp dueDate){
		if(dueDate == null)return;
		// Si la fecha de vencimiento de la factura se encuentra después de la
		// fecha de login, entonces existen facturas vencidas del cliente
		if(TimeUtil.getDiffDays(dueDate,Env.getDate()) > 0){
			existsOverdueInvoices = true;
		}
	}
		
	/**
	 * Aplica el esquema de descuento a las facturas existentes si pueden ser
	 * aplicables según cada calculator discount propio
	 */
	public void applyBPartnerDiscount(){
		reciboDeCliente.applyBPartnerDiscount();
	}
	
	
	public MDiscountSchema getDiscountFrom(MEntidadFinancieraPlan plan){
		return reciboDeCliente.getDiscountFrom(plan);
	}
	
	public MDiscountSchema getDiscountFrom(MPOSPaymentMedium paymentMedium){
		return reciboDeCliente.getDiscountFrom(paymentMedium);
	}
	
	public MDiscountSchema getDiscount(MPOSPaymentMedium paymentMedium, MEntidadFinancieraPlan plan){
		return reciboDeCliente.getDiscount(paymentMedium, plan);
	}
	
	/**
	 * @param discountSchema
	 * @param baseAmt
	 */
	public void updateGeneralDiscount(MDiscountSchema discountSchema){
		reciboDeCliente.setCurrentGeneralDiscountSchema(discountSchema);
	}

	public MDiscountSchema getCurrentGeneralDiscount(){
		return reciboDeCliente.getCurrentGeneralDiscountSchema();
	}
	
	/**
	 * @param verifyApplication
	 *            true si se debe verificar si es posible aplicar el descuento
	 *            de entidad comercial en base a configuración de descuento,
	 *            false si solo se debe retornar el descuento de entidad
	 *            comercial configurado
	 * @return esquema de descuentos de la entidad comercial o null caso que no
	 *         exista ninguno configurado o no se pueda aplicar (si es true el
	 *         parámetro)
	 */
	public MDiscountSchema getbPartnerDiscountSchema(boolean verifyApplication){
		MDiscountSchema discountSchema = reciboDeCliente.getbPartnerDiscountSchema();
		if(verifyApplication){
			if(discountSchema != null){
				if (!reciboDeCliente.isBPartnerDiscountApplicable(
						discountSchema.getDiscountContextType(), getBPartner()
								.getDiscountContext())) {
					discountSchema = null;
				}
			}
		}
		return discountSchema;
	}
	
	@Override
	protected void updateInvoicesModel(Vector<Integer> facturasProcesar, Vector<BigDecimal> manualAmounts, Vector<BigDecimal> manualAmountsOriginal, Vector<ResultItemFactura> resultsProcesar){
		reciboDeCliente.clear();
		int totalInvoice = facturasProcesar.size();
		BigDecimal paymentTermDiscount;
		for (int i = 0; i < totalInvoice ;i++) {
//			reciboDeCliente.add(AD_Org_ID,facturasProcesar.get(i),manualAmounts.get(i), true);
			paymentTermDiscount = resultsProcesar.get(i).getPaymentTermDiscount();
			reciboDeCliente.add(facturasProcesar.get(i),manualAmounts.get(i),manualAmountsOriginal.get(i), paymentTermDiscount, true);
		}
		
		// Creo la factura global
		reciboDeCliente.makeGlobalInvoice();
	}
	
	
	public BigDecimal getToPayAmount(MDiscountSchema discountSchema){
		BigDecimal toPay = BigDecimal.ZERO;
		if(m_esPagoNormal){
			toPay = reciboDeCliente.getToPayAmt(discountSchema);
		}
		else{
			toPay = getSaldoMediosPago();
		}
		return toPay;
	}
	
	/**
	 * @param discountContextType
	 *            tipo de contexto de descuento
	 * @return Indica si son aplicables los descuentos por medios de pagos en el
	 *         contexto pasado como parámetro
	 */
	public boolean isPaymentMediumDiscountApplicable(String discountContextType) {
		return reciboDeCliente
				.isGeneralDocumentDiscountApplicable(discountContextType);
	}
	
	@Override
	public void updateAditionalInfo(){
		// Actualizo el descuento de entidad comercial
		reciboDeCliente.updateBPDiscountSchema();
	}

	/**
	 * Suma los descuentos realizados al recibo de cliente (a todas las
	 * facturas)
	 * 
	 * @return suma de los descuentos aplicados hasta el momento
	 */
	public BigDecimal getSumaDescuentos(){
		return reciboDeCliente.getTotalDiscountAmt();
	}
	
	@Override
	public void updateAddingMedioPago(MedioPago mp){
		if(getToPayAmount(null).compareTo(BigDecimal.ZERO) != 0){
			// Agregar el medio de pago en el recibo
			reciboDeCliente.addMedioPago(mp);
		}
	}

	@Override
	public void updateRemovingMedioPago(MedioPago mp){
		// Eliminar el medio de pago en el recibo
		reciboDeCliente.removeMedioPago(mp);
	}
	
	@Override
	protected void updateAddingRetencion(RetencionProcessor processor){
		if(getToPayAmount(null).compareTo(BigDecimal.ZERO) != 0){
			// Agregar la retención en el recibo
			reciboDeCliente.addRetencion(processor);
		}
	}

	@Override
	protected void updateRemovingRetencion(RetencionProcessor processor){
		// Eliminar la retencion en el recibo
		reciboDeCliente.removeRetencion(processor);
	}
	
	/**
	 * Actualiza todos los descuentos
	 */
	public void updateDiscounts(){
		// Actualizar descuentos
		reciboDeCliente.updateDiscounts();
	}

	@Override
	public void addDebit(MInvoice invoice){
		reciboDeCliente.addDebit(invoice);
	}
	
	protected List<Invoice> ordenarFacturas(List<Invoice> invoicesToSort) {
		Comparator<Invoice> cmp = new Comparator<Invoice>() {
			public int compare(Invoice arg0, Invoice arg1) {
				BigDecimal b0 = arg0.getManualAmt();
				BigDecimal b1 = arg1.getManualAmt();
				return b0.compareTo(b1);
			}
		};
		Invoice[] invoicesSorted = new Invoice[invoicesToSort.size()];
		invoicesToSort.toArray(invoicesSorted);		
		Arrays.sort(invoicesSorted, cmp);
		return Arrays.asList(invoicesSorted);
	}
	
	@Override
	public void updateOrg(int orgID){
		super.updateOrg(orgID);
		orgID = orgID != 0?orgID:Env.getAD_Org_ID(getCtx());
		orgInfo = MOrgInfo.get(getCtx(), orgID);
		// Tomar la configuración de descuentos de la organización seleccionada
		reciboDeCliente.updateOrg(orgID);
		// Obtener el punto de venta de cajas diarias
		setPOS(getPOSNumber());
		// Obtener la caja de la caja diaria actual
		initCashID();
	}

	/**
	 * @return true si es posible obtener el punto de venta 
	 */
	public boolean autoGettingPOSValidation(){
		return LOCALE_AR_ACTIVE && getPOSNumber() != null;
	}

	/**
	 * @return true si existe la posibilidad de obtener el punto de venta
	 *         automáticamente, false caso contrario
	 */
	public boolean mustGettingPOSNumber(){
		return LOCALE_AR_ACTIVE;
	}

	/**
	 * Obtengo el nro de punto de venta para el usuario actual. Primero verifico
	 * la caja diaria activa, sino obtengo de la configuración del TPV para ese
	 * usuario y organización. Si existe más de una configuración no se coloca
	 * ninguna para que el usuario inserte la adecuada.
	 * 
	 * @return nro de punto de venta para el usuario y organización actual, null
	 *         si no existe ninguna o más de una
	 */
	public Integer getPOSNumber(){
		// Obtenerlo de la caja diaria
		Integer posNro = MPOSJournal.getCurrentPOSNumber(null);
		boolean error = true;
		// Si no existe, directamente el pto de venta del usuario
		if(Util.isEmpty(posNro, true)){
			// Verificar los nros de los puntos de venta, si hay mas de uno
			// dejar vacío para que lo complete el usuario
			List<MPOS> poss = MPOS.get(getCtx(), AD_Org_ID, null, getTrxName());
			if(poss.size() == 1){
				posNro = poss.get(0).getPOSNumber();
			}
			else if(poss.size() > 1){
				POS_ERROR_MSG = "CanGetPOSNumberButMoreThanOne";
				error = false;
			}
		}
		if(Util.isEmpty(posNro, true) && error){
			posNro = null;
			POS_ERROR_MSG = DEFAULT_POS_ERROR_MSG;
		}
		return posNro;
	}
	
	/**
	 * @return el cargo de cobro de facturas vencidas de la organización
	 */
	public BigDecimal getOrgCharge(){
		BigDecimal charge = BigDecimal.ZERO;
		if (existsOverdueInvoices && orgInfo != null) {
			charge = orgInfo.getOverdueInvoicesCharge();
		}
		return charge;
	}
	
	public Integer getPOS(){
		return POS;
	}
	
	public void setPOS(Integer pOS) {
		POS = pOS;
	}

	/**
	 * Este método fue modificado casi en su totalidad para que utilice la funcionalidad
	 * de la clase POCRGenerator.
	 */
	@Override
	public void updateOnlineAllocationLines(Vector<MedioPago> pays) throws AllocationGeneratorException{
		// Eliminar todos los allocation anteriores
		onlineAllocationLines = null;
		onlineAllocationLines = new ArrayList<AllocationLine>();
	
		Vector<MedioPago> credits = new Vector<MedioPago>( pays );
		Vector<Invoice> debits = new Vector<Invoice>(ordenarFacturas(reciboDeCliente.getRealInvoices()));
		
		// Agrego las facturas al generador
		for (Invoice f : debits) {
			int invoiceID = f.getInvoiceID();
			BigDecimal payAmount = f.getManualAmtOriginal().add(f.getTotalPaymentTermDiscountOriginalCurrency());
			getPoGenerator().addInvoice(invoiceID, payAmount);
		}	
		
		// Agrego los medios de pagos al generador	
		for (MedioPago pago : credits) {
			pago.addToGenerator(getPoGenerator());
		}
		
		// dREHER sep 24, aviso al generador si debe incluir/emitir dif de cambio
		getPoGenerator().setInclude(isCintoloInclude);
		getPoGenerator().setEmit(isCintoloEmit);
		// OP#8787 solo aplica cuando se emite
		getPoGenerator().setExchangeDifDocTypeID(isCintoloEmit ? cintoloExchangeDifDocTypeID : 0);
		
		// Se crean las líneas de imputación entre las facturas y los pagos
		getPoGenerator().generateLines();
	}
	
	@Override
	protected void makeCustomDebitsCredits(Vector<MedioPago> pays) throws Exception{
		// Crear los débitos para recargos
		// Crear medios de pago de crédito para descuentos
		// Obtener la suma de descuentos agrupada por tasa de impuesto y crear las
		// líneas de factura en la factura que corresponda
//		BigDecimal discountSum = getSumaDescuentos();
//		// FIXME qué pasa cuando se aplicaron descuentos y recargos a la vez
//		// donde el total da 0?
//		if (discountSum.compareTo(BigDecimal.ZERO) == 0
//				&& getTotalPaymentTermDiscount().compareTo(BigDecimal.ZERO) == 0) {
//			return;
//		}
		// Resetear los débitos y créditos custom ya que se generan nuevamente,
		// sacarlos del recibo de cliente si existen
		for (MInvoice customInvoice : customCreditInvoices.keySet()) {
			reciboDeCliente.removeMedioPago(customCreditInvoices.get(customInvoice));
		}
		for (MInvoice customInvoice : customDebitInvoices) {
			reciboDeCliente.removeDebit(customInvoice);
		}
		customCreditInvoices.clear();
		customDebitInvoices.clear();
		customInvoices.clear();
		// Obtener la suma de descuentos/recargos por tipo de descuento
		Map<String, BigDecimal> discountsPerKind = reciboDeCliente.getDiscountsSumPerKind();
		Set<String> kinds = discountsPerKind.keySet();
		MInvoice credit = null;
		MInvoice debit = null;
		MInvoice inv = null; 
		MInvoiceLine invoiceLine = null; 
		BigDecimal amt;
		boolean isCredit;
		boolean createInvoice;
		MTax tax = MTax.getTaxExemptRate(getCtx(),getTrxName());
		for (String discountKind : kinds) {
			amt = discountsPerKind.get(discountKind);
			if(amt!=null && amt.compareTo(BigDecimal.ZERO) != 0){
				isCredit = amt.compareTo(BigDecimal.ZERO) > 0;
				// Si es cargo por organización entonces el monto de cargo viene
				// positivo, no es descuento sino recargo por eso hay que
				// intercambiar el valor 
				if(discountKind.equals(ReciboDeCliente.CHARGE_DISCOUNT)){
					isCredit = !isCredit;
				}
				createInvoice = isCredit?credit == null:debit==null;
				if(createInvoice){
					// Crear la factura
					inv = createCreditDebitInvoice(isCredit);
					inv.setBPartner(getBPartner());
					inv.setC_Project_ID(getProjectID());
					inv.setC_Campaign_ID(getCampaignID());
					inv.setApplyPercepcion(false);
					if(!inv.save()){
						throw new Exception("Can't create " + (isCredit ? "credit" : "debit")
								+ " document for discounts. Original Error: "+CLogger.retrieveErrorAsString());
					}
					if(isCredit){
						credit = inv;
					}
					else{
						debit = inv;
					}
				}
				// Si es crédito 
				inv = isCredit?credit:debit;
				// Creo la línea de la factura
				invoiceLine = createInvoiceLine(inv,isCredit,amt,tax,discountKind);				
				if(!invoiceLine.save()){
					throw new Exception("Can't create " + (isCredit ? "credit" : "debit")
							+ " document line for discounts. Original Error: "+CLogger.retrieveErrorAsString());  
				}
			}
		}
		// - Si es hay crédito lo guardo como un medio de pago
		// - Si es débito lo guardo donde se encuentran las facturas
		if(credit != null){
			// Refrescar la factura con la de la base 
			credit = refreshInvoice(credit.getCtx(), credit.getC_Invoice_ID(), getTrxName());
			credit.setSkipExtraValidations(true);
			inv.setApplyPercepcion(false);
			// Completar el crédito en el caso que no requiera impresión fiscal,
			// ya que si requieren se realiza al final del procesamiento
			if(!needFiscalPrint(credit)){
				credit.setSkipAutomaticCreditAllocCreation(true);
				processDocument(credit, MInvoice.DOCACTION_Complete);
			}
			// Asociar como medio de pago
			MedioPagoCredito credito = new MedioPagoCredito(true);
			credito.setC_invoice_ID(credit.getID());
			credito.setImporte(credit.getGrandTotal());
			pays.add(credito);
			// Agregarla a la lista local para después jugar con ellas para la
			// cuenta corriente del cliente
			customCreditInvoices.put(credit, credito);
			customInvoices.add(credit);
		}
		if(debit != null){
			// Refrescar la factura con la de la base 
			debit = refreshInvoice(debit.getCtx(), debit.getC_Invoice_ID(), getTrxName());
			debit.setSkipExtraValidations(true);
			inv.setApplyPercepcion(false);
			// Completar el crédito en el caso que no requiera impresión fiscal,
			// ya que si requieren se realiza al final del procesamiento
			if(!needFiscalPrint(debit)){
				processDocument(debit, MInvoice.DOCACTION_Complete);
			}
			// Agregarlo como nuevo débito
			addDebit(debit);
			// Agregarla a la lista local para después jugar con ellas para la
			// cuenta corriente del cliente
			customDebitInvoices.add(debit);
			customInvoices.add(debit);
		}
	}

	protected MInvoice refreshInvoice(Properties ctx, Integer invoiceID, String trxName){
		MInvoice invoice = new MInvoice(ctx, invoiceID, trxName);
		// Se indica que no se debe crear una línea de caja al completar la factura ya
		// que es el propio TPV el que se encarga de crear los pagos e imputarlos con
		// la factura (esto soluciona el problema de líneas de caja duplicadas que 
		// se había detectado).
		invoice.setCreateCashLine(false);
		// Seteo el bypass de la factura para que no chequee el saldo del
		// cliente porque ya lo chequea el tpv
		invoice.setCurrentAccountVerified(true);
		// Seteo el bypass para que no actualice el crédito del cliente ya
		// que se realiza luego al finalizar las operaciones
		invoice.setUpdateBPBalance(false);
		return invoice;
	}
	
	/**
	 * Creo una factura como crédito o débito, dependiendo configuración.
	 * 
	 * @param credit
	 *            true si se debe crear un crédito o false si es débito
	 * @return factura creada
	 * @throws Exception en caso de error
	 */
	protected MInvoice createCreditDebitInvoice(boolean credit) throws Exception{
		MInvoice invoice = new MInvoice(getCtx(), 0, getTrxName());
		invoice.setBPartner(getBPartner());
		// Setear el tipo de documento
		invoice = setDocType(invoice, credit);
		
		if(LOCALE_AR_ACTIVE){
			invoice = addLocaleARData(invoice, credit);
		}
		
		// Se indica que no se debe crear una línea de caja al completar la factura ya
		// que es el propio TPV el que se encarga de crear los pagos e imputarlos con
		// la factura (esto soluciona el problema de líneas de caja duplicadas que 
		// se había detectado).
		invoice.setCreateCashLine(false);
		
		// La forma de pago es la del RC
		invoice.setPaymentRule(getPaymentRule());
		
		invoice.setDocAction(MInvoice.DOCACTION_Complete);
		invoice.setDocStatus(MInvoice.DOCSTATUS_Drafted);
		// Seteo el bypass de la factura para que no chequee el saldo del
		// cliente porque ya lo chequea el tpv
		invoice.setCurrentAccountVerified(true);
		// Seteo el bypass para que no actualice el crédito del cliente ya
		// que se realiza luego al finalizar las operaciones
		invoice.setUpdateBPBalance(false);
		return invoice;
	}

	/**
	 * Setea el tipo de documento a la factura parámetro
	 * 
	 * @param invoice
	 *            factura a modificar
	 * @param isCredit
	 *            booleano que determina si lo que estoy creando es un débito o
	 *            un crédito
	 * @return factura con el tipo de doc seteada
	 */
	protected MInvoice setDocType(MInvoice invoice, boolean isCredit) throws Exception{
		// Obtengo el doctype de configuración
		Integer docType = null;
		String generalDocType = null;
		if(isCredit){
			generalDocType = reciboDeCliente.getGeneralCreditDocType();
			if(generalDocType != null && generalDocType.equals(MDiscountConfig.CREDITDOCUMENTTYPE_Other)){
				docType = reciboDeCliente.getCreditDocType();
			}
		}
		else{
			generalDocType = reciboDeCliente.getGeneralDebitDocType();
			if(generalDocType != null && generalDocType.equals(MDiscountConfig.DEBITDOCUMENTTYPE_Other)){
				docType = reciboDeCliente.getDebitDocType();
			}
		}
		// Si el tipo de documento general es null, entonces error
		if(generalDocType == null){
			throw new Exception(Msg.getMsg(getCtx(), "DocTypeNotConfiguredForDiscountRecharge"));
		}
		MDocType documentType = null;
		// Si tengo un tipo de documento real configurado, entonces obtengo ese
		// tipo de doc
		if(docType != null){
			documentType = new MDocType(getCtx(), docType, getTrxName());
		}
		// Si todavía no encontré el tipo de doc, lo busco en base al general y
		// si estamos sobre Locale_Ar activo
		if(documentType == null){
			// Obtener la clave del tipo de documento a general
			String docTypeKey = getRealDocTypeKey(generalDocType, isCredit);
			// Si está activo locale_ar entonces se debe obtener en base al pto de venta y la letra
			if(LOCALE_AR_ACTIVE){
				MLetraComprobante letra = getLetraComprobante();
				if(Util.isEmpty(getPOS(),true)) throw new Exception(getMsg("NotExistPOSNumber"));
				Integer posNumber = Integer.valueOf(getPOS());
				// Se obtiene el tipo de documento para la factura.
				documentType = MDocType.getDocType(getCtx(), invoice.getAD_Org_ID(), docTypeKey,
						letra.getLetra(), posNumber, getTrxName());
				if (documentType == null) {
					throw new Exception(Msg.getMsg(getCtx(),
							"NonexistentPOSDocType", new Object[] { letra,
									posNumber }));
				}
				if(!Util.isEmpty(posNumber,true)){
					invoice.setPuntoDeVenta(posNumber);
				}
			}
			else{
				// Tipo de documento en base a la key
				documentType = MDocType.getDocType(getCtx(), docTypeKey, getTrxName()); 
			}
		}
		invoice.setC_DocTypeTarget_ID(documentType.getID());
		return invoice;
	}

	/**
	 * Obtener la letra del comprobante
	 * 
	 * @return letra del comprobante
	 * @throws Exception
	 *             si la compañía o el cliente no tienen configurado una
	 *             categoría de IVA y si no existe una Letra que los corresponda
	 */
	protected MLetraComprobante getLetraComprobante() throws Exception{
		Integer categoriaIVAclient = CalloutInvoiceExt.darCategoriaIvaClient();
		Integer categoriaIVACustomer = getBPartner().getC_Categoria_Iva_ID();
		// Se validan las categorias de IVA de la compañia y el cliente.
		if (categoriaIVAclient == null || categoriaIVAclient == 0) {
			throw new Exception(getMsg("ClientWithoutIVAError"));
		} else if (categoriaIVACustomer == null || categoriaIVACustomer == 0) {
			throw new Exception(getMsg("BPartnerWithoutIVAError"));
		}
		// Se obtiene el ID de la letra del comprobante a partir de las categorias de IVA.
		Integer letraID = CalloutInvoiceExt.darLetraComprobante(categoriaIVACustomer, categoriaIVAclient);
		if (letraID == null || letraID == 0){
			throw new Exception(getMsg("LetraCalculationError"));
		}
		// Se obtiene el PO de letra del comprobante.
		return new MLetraComprobante(getCtx(), letraID, getTrxName());
	}

	/**
	 * Obtener la clave del tipo de documento real en base al general y si el
	 * comprobante que estoy creando es un crédito o un débito
	 * 
	 * @param generalDocType
	 *            tipo de documento general
	 * @param isCredit
	 *            true si estamos ante un crédito, false caso contrario
	 * @return
	 */
	protected String getRealDocTypeKey(String generalDocType, boolean isCredit){
		// La lista de tipos de documento generales tiene como value los doc
		// type keys de los tipos de documento
		String docTypeKey = generalDocType;
		// Para Locale AR, Abono de Cliente es Nota de Crédito o Nota de Débito
		// dependiendo si estamos creando un crédito o un débito respectivamente 
		if(LOCALE_AR_ACTIVE){
			// Nota de Crédito
			if (isCredit
					&& generalDocType
							.equals(MDiscountConfig.CREDITDOCUMENTTYPE_CreditNote)) {
				docTypeKey = MDocType.DOCTYPE_CustomerCreditNote;
			}
			// Nota de Débito
			if (!isCredit
					&& generalDocType
							.equals(MDiscountConfig.DEBITDOCUMENTTYPE_DebitNote)) {
				docTypeKey = MDocType.DOCTYPE_CustomerDebitNote;
			}
		}
		return docTypeKey;
	}
	
	/**
	 * Agregar la info de locale ar necesaria a la factura con localización
	 * argentina.
	 * 
	 * @param invoice
	 *            factura
	 * @param credit true si estamos ante un crédito, false si es débito
	 * @return factura parámetro con toda la info localeAr necesaria cargada
	 * @throws Exception en caso de error
	 */
	protected MInvoice addLocaleARData(MInvoice invoice, boolean credit) throws Exception{
		MLetraComprobante letraCbte = getLetraComprobante();
		// Se asigna la letra de comprobante, punto de venta y número de comprobante
		// a la factura creada.
		invoice.setC_Letra_Comprobante_ID(letraCbte.getID());
		// Nro de comprobante.
		Integer nroComprobante = CalloutInvoiceExt
				.getNextNroComprobante(invoice.getC_DocTypeTarget_ID());
		if (nroComprobante != null)
			invoice.setNumeroComprobante(nroComprobante);
		
		// Asignación de CUIT en caso de que se requiera.
		String cuit = getBPartner().getTaxID();
		invoice.setCUIT(cuit);
		
		// Setear una factura original al crédito que estamos creando
		if(credit && LOCALE_AR_ACTIVE){
			// Obtengo la primer factura como random (la impresora fiscal puede tirar un error si no existe una factura original seteada)
			Invoice firstInvoice = reciboDeCliente.getRealInvoices().get(0);
			if(firstInvoice != null){
				invoice.setC_Invoice_Orig_ID(firstInvoice.getInvoiceID());
			}
		}
		
		return invoice;
	}

	/**
	 * Crea una línea de factura de la factura y datos parámetro.
	 * 
	 * @param invoice
	 *            factura
	 * @param isCredit
	 *            true si estamos creando un crédito, false caso contrario
	 * @param amt
	 *            monto de la línea
	 * @param tax
	 *            impuesto para la línea
	 * @param discountKind
	 *            tipo de descuento para obtener el artículo correspondiente de
	 *            la configuración de descuentos
	 * @return línea de la factura creada
	 * @throws Excepción
	 *             en caso de error
	 */
	public MInvoiceLine createInvoiceLine(MInvoice invoice, boolean isCredit, BigDecimal amt, MTax tax, String discountKind) throws Exception{
		MInvoiceLine invoiceLine = new MInvoiceLine(invoice);
		invoiceLine.setQty(1);
		// Setear el precio con el monto del descuento
		amt = amt.abs();
		Integer sign = reciboDeCliente.getGeneralDocTypeSign(isCredit);
		amt = amt.multiply(new BigDecimal(sign));
		invoiceLine.setPriceEntered(amt);
		invoiceLine.setPriceActual(amt);
		invoiceLine.setPriceList(amt);
		invoiceLine.setC_Tax_ID(tax.getID());
		invoiceLine.setLineNetAmt();
		invoiceLine.setC_Project_ID(invoice.getC_Project_ID());
		// Setear el artículo
		// Buscar el artículo en la config
		Integer productID = reciboDeCliente.getConfigProductID(isCredit, discountKind);
		if(Util.isEmpty(productID,true)){
			throw new Exception(
					"Falta configuracion de articulos para crear créditos/débitos para descuentos/recargos");
		}
		invoiceLine.setM_Product_ID(productID);
		return invoiceLine;
	}

	/**
	 * Indica si la factura debe ser emitida mediante un controlador fiscal.
	 * @param invoice Factura a evaluar.
	 */
	private boolean needFiscalPrint(MInvoice invoice) {
		return MDocType.isFiscalDocType(invoice.getC_DocTypeTarget_ID())
				&& LOCALE_AR_ACTIVE;
	}
	
	/**
	 * Procesa la factura en base a un docaction parámetro
	 * 
	 * @param invoice
	 *            factura
	 * @param docAction
	 *            acción
	 * @throws Exception
	 *             si hubo error al realizar el procesamiento o al guardar
	 */
	public void processDocument(MInvoice invoice, String docAction) throws Exception{
		// Procesar el documento
		if(!invoice.processIt(docAction)){
			throw new Exception(invoice.getProcessMsg());
		}
		// Guardar
		if(!invoice.save()){
			throw new Exception(CLogger.retrieveErrorAsString());
		}
	}
	
	@Override
	public BigDecimal getSaldoMediosPago() {
		BigDecimal saldo = super.getSaldoMediosPago();
		saldo = saldo.subtract(getSumaDescuentos());

		return saldo;
	}
		
	@Override
	public BigDecimal getSumaTotalPagarFacturas() {
		BigDecimal suma = new BigDecimal(0);
		
		if (m_esPagoNormal) {
			suma = super.getSumaTotalPagarFacturas();
			suma = suma.add(existsOverdueInvoices ? getOrgCharge()
					: BigDecimal.ZERO); 
		} else {
			suma = m_montoPagoAnticipado;
		}
		
		if(suma==null)
			suma = new BigDecimal(0);
		
		// OP#8516 Con tasa propia del recibo en moneda extranjera el importe a cobrar es el total a la tasa
		// del recibo: la diferencia de cambio (NC/ND) cierra la factura valuada a su tasa y no se suma ni
		// se resta al efectivo (criterio de Siasa: pesos cobrados = USD x tasa del cobro)
		if(usaTasaComprobante(getExchangeRateCurrencyID()))
			return suma;
		
		// dREHER sep 24
		if(!isCintoloEmit && !isCintoloInclude)
			return suma;
		
		// CINTOLO: Se recalcula el total en base a si se incluye o no la diferencia de cambio
		if(!isCintoloEmit || (isCintoloEmit && !isCintoloInclude && calculateExchangeDifference().signum() != 0)) {
			debug("Antes... Suma= " + suma + " resta= " + exchangeDifference + " final= " + suma.subtract(exchangeDifference!=null?exchangeDifference:Env.ZERO));	
			// suma = suma.subtract(exchangeDifference!=null?exchangeDifference:Env.ZERO);
		}
		
		// dREHER sep 24
		if(isCintoloEmit && isCintoloInclude) {
			debug("Ahora... Emite e incluye. Sumar al total de la FC la dif de cambio... total sin DC: " + suma + " final= " + suma.add(exchangeDifference!=null?exchangeDifference:Env.ZERO));
			suma = suma.add(exchangeDifference!=null?exchangeDifference:Env.ZERO);
		}
		
		return suma;
	}
	
	@Override
	public BigDecimal getAllocationHdrTotalAmt(){
		BigDecimal hdrAmt = BigDecimal.ZERO; 
		if(m_esPagoNormal){
			hdrAmt = reciboDeCliente.getTotalAPagar();
		}
		else{
			hdrAmt = m_montoPagoAnticipado;
		}
		return hdrAmt; 
	}
	
	@Override
	protected void performAditionalCustomCurrentAccountWork(MOrg org, CurrentAccountManager manager) throws Exception{
		// Itero por las facturas creadas y realizo las tareas adicionales
		for (MInvoice invoice : customInvoices) {
			performAditionalCurrentAccountWork(org, getBPartner(), manager, invoice, true);
		}
	}
	
	@Override
	public void reset(){
		super.reset();
		reciboDeCliente = new ReciboDeCliente(getCtx(),getTrxName());
		customInvoices = new ArrayList<MInvoice>();
		customDebitInvoices = new ArrayList<MInvoice>();
		customCreditInvoices = new HashMap<MInvoice, VOrdenPagoModel.MedioPago>();
		existsOverdueInvoices = false;
	}
	
	public BigDecimal getSaldoMediosPago(boolean finishing){
		if(!finishing)return getSaldoMediosPago();
		BigDecimal saldo = super.getSaldoMediosPago();
		if (saldo.compareTo(BigDecimal.ZERO) != 0
				&& saldo.abs().compareTo(ReciboDeCliente.ROUND_TOLERANCE) > 0) {
			saldo = saldo.subtract(getSumaDescuentos());
		}
		return saldo;
	}
	
	/**
	 * Verificar si estamos cobrando facturas vencidas
	 */
	public void updateOverdueInvoicesCharge(){
		Timestamp dueDate = null;
		existsOverdueInvoices = false;
		if(m_facturas != null){
			for (ResultItem f : m_facturas) {
				ResultItemFactura fac = (ResultItemFactura) f;
				// dREHER controlar valores nulos
				if (fac.getManualAmtClientCurrency()!= null && fac.getManualAmtClientCurrency().signum() > 0) {
					dueDate = (Timestamp) fac.getItem(m_facturasTableModel
							.getDueDateColIdx());
					setIsOverdueInvoice(dueDate);
				}
			}
		}
		// Actualizo el recibo con el monto de cargo de la organización
		reciboDeCliente.setOrgCharge(getOrgCharge());
	}

	/**
	 * @return monto equivalente al total abierto de las facturas a fecha de
	 *         vencimiento menor o igual a la actual o del mismo mes + cargo si
	 *         hubiere
	 */
	public BigDecimal getDefaultGroupingValue(){
		BigDecimal defaultValue = BigDecimal.ZERO;
		int totalInvoices = m_facturas.size();
    	ResultItemFactura fac;
    	boolean charged = false;
    	boolean stop = false;
    	Timestamp dueDate;
    	Timestamp loginDate = Env.getDate();
    	Calendar loginCalendar = Calendar.getInstance();
    	loginCalendar.setTimeInMillis(loginDate.getTime());
    	Calendar dueCalendar = Calendar.getInstance();
		// Itero por las facturas y voy asignandoles el monto de agrupación
		// desde la mas antigua a la mas nueva hasta llegar a que la fecha de
		// vencimiento sea mayor a la actual o que se encuentre en el mismo mes 
		for (int i = 0; i < totalInvoices && !stop; i++) {
			fac = (ResultItemFactura) m_facturas.get(i);
			dueDate = (Timestamp)fac.getItem(m_facturasTableModel.getDueDateColIdx());
			if(dueDate != null){
				dueCalendar.setTimeInMillis(dueDate.getTime());
			}
			// Paro cuando encuentro una fecha de vencimiento mayor a la fecha
			// actual o se encuentra en el mismo mes 
			stop = dueDate != null
					&& (TimeUtil.getDiffDays(loginDate, dueDate) > 0 
							||	((loginCalendar
									.get(Calendar.YEAR) == dueCalendar
									.get(Calendar.YEAR)) && (loginCalendar
									.get(Calendar.MONTH) == dueCalendar
									.get(Calendar.MONTH))));
			if(!stop){
				// Verifico la fecha de vencimiento ya que debo incrementar con el
				// cargo de la organización
				if(!charged){
					setIsOverdueInvoice(dueDate);
					if (getOrgCharge().compareTo(BigDecimal.ZERO) > 0) {
						defaultValue = defaultValue.add(getOrgCharge());
						charged = true;
					}
				}
				defaultValue = defaultValue.add(fac.getToPayAmt());
			}
		}
		return defaultValue;
	}
	
	
	/**
	 * Actualizar los montos manuales de las facturas prorateando el monto
	 * grupal parámetro
	 * 
	 * @param groupingAmt
	 *            monto de agrupación
	 */
	public void updateGroupingAmtInvoices(BigDecimal groupingAmt){
		// Actualizar los montos manuales
    	BigDecimal amt = groupingAmt;
    	int totalInvoices = m_facturas.size();
    	ResultItemFactura fac;
    	BigDecimal currentManualAmt, toPay;
    	boolean chargeDecremented = false;
		// Itero por las facturas y voy asignandoles el monto de agrupación
		// desde la mas antigua a la mas nueva
    	int i = 0;
		for (; i < totalInvoices && amt.compareTo(BigDecimal.ZERO) > 0; i++) {
			fac = (ResultItemFactura) m_facturas.get(i);
			// Verifico la fecha de vencimiento ya que debo decrementar primero
			// el cargo de la organización
			// CUIDADO: La lista de facturas debe ir ordenada de forma
			// ascendente por la fecha de vencimiento
			if(!chargeDecremented){
				setIsOverdueInvoice((Timestamp) fac.getItem(m_facturasTableModel
						.getDueDateColIdx()));
				if (getOrgCharge().compareTo(BigDecimal.ZERO) > 0) {
					amt = amt.subtract(getOrgCharge());
					chargeDecremented = true;
				}
			}
			// Si el monto es mayor a 0 sigo. Quizás con el decremento del cargo
			// se volvió a 0 o menor. Si se volvió menor habrá un problema con
			// la factura o cuota anterior por eso debe ir ordenado por fecha de
			// vencimiento ascendente 
			if(amt.compareTo(BigDecimal.ZERO) > 0){
				// A pagar (open amt - descuento de payment term)
				toPay = fac.getToPayAmt();
				// Si el monto a pagar es mayor a 
				if(toPay.compareTo(amt) > 0){
					currentManualAmt = amt;
				}
				else{
					currentManualAmt = toPay;
				}
				fac.setManualAmtClientCurrency(currentManualAmt);
				actualizarPagarConPagarCurrency(i, fac, (Integer) m_facturas.get(i).getItem(m_facturasTableModel.getCurrencyColIdx()), false);
				amt = amt.subtract(currentManualAmt);
			}
		}
		// Dejar en 0 las facturas restantes
		for (; i < totalInvoices; i++) {
			fac = (ResultItemFactura) m_facturas.get(i);
			fac.setManualAmount(BigDecimal.ZERO);
		}
	}

	/**
	 * Calcula la fecha de pago del cheque a partir del plazo de pago
	 * configurado del medio de pago
	 * 
	 * @param fechaEmi
	 *            fecha de emisión
	 * @param paymentMedium
	 *            medio de pago
	 * @return fecha de pago del cheque
	 */
	public Date getFechaPagoCheque(Date fechaEmi, MPOSPaymentMedium paymentMedium){
		Calendar dueCalendar = Calendar.getInstance();
    	dueCalendar.setTimeInMillis(fechaEmi.getTime());
    	String checkDeadLine = paymentMedium.getCheckDeadLine();
    	dueCalendar.add(Calendar.DATE, Integer.parseInt(checkDeadLine));
    	return dueCalendar.getTime();
	}

	/**
	 * @return el total de descuento/recargo de esquema de vencimientos. Si es
	 *         negativo es recargo, positivo descuento
	 */
	public BigDecimal getTotalPaymentTermDiscount(){
		return reciboDeCliente.getGlobalInvoice().getTotalPaymentTermDiscount();
	}

	/**
	 * @return value del proceso de impresión de facturas
	 */
	protected String getInvoiceReportValue(){
		return "Factura (Impresion)";
	}
	
	@Override
	public void printCustomDocuments(ASyncProcess asyncProcess){
		if(customInvoices == null || customInvoices.size() == 0)return;
		// Traer el id del proceso que se encarga de imprimir los comprobantes
		// facturas
		int defaultProcessID = DB.getSQLValue( null, "SELECT AD_Process_ID FROM AD_Process WHERE value='" + getInvoiceReportValue()+ "' " );
		if(defaultProcessID <= 0)return;
		int tableID = DB.getSQLValue( null, "SELECT ad_table_id FROM AD_Table WHERE tablename = 'C_Invoice'" );
		Integer processID = defaultProcessID;
		MDocType docType;
		ProcessInfo pi;
		MPInstance instance;
		// Imprimir los débitos y créditos creados
		for (MInvoice invoice : customInvoices) {
			// Imprimir la factura actual
			// Si necesita impresión fiscal significa que no se completó
			// anteriormente la factura, por lo que se debe completar y así
			// imprimir
			if (!needFiscalPrint(invoice)) {
	        	docType = new MDocType(m_ctx, invoice.getC_DocTypeTarget_ID(), null);
				processID = Util.isEmpty(docType.getAD_Process_ID(), true) ? defaultProcessID
						: docType.getAD_Process_ID();
				// Crear la instancia del proceso
	        	instance = new MPInstance(Env.getCtx(), processID, 0, null);
	            if( !instance.save()) {
	            	log.log(Level.SEVERE, "Error at mostrarInforme: instance.save()");
	                return;
	            }
	            // Crear el processinfo
	            pi = new ProcessInfo( "Factura",processID );
	            pi.setAD_PInstance_ID( instance.getAD_PInstance_ID());
	            pi.setRecord_ID(invoice.getID());
	            pi.setAD_User_ID(instance.getAD_User_ID());
	            pi.setTable_ID(tableID);
	           
	            ProcessCtl worker = new ProcessCtl( asyncProcess, pi, null );
	            worker.start();
			}
		}
	}

	@Override
	public void doPostProcesarNormalCustom() throws Exception{
		// Completar los documentos custom realizados en el caso que requieran
		// impresión fiscal
		for (MInvoice invoice : customInvoices) {
			if (needFiscalPrint(invoice)) {
				invoice.setSkipAutomaticCreditAllocCreation(true);
				// Completar la factura
				processDocument(invoice, MInvoice.DOCACTION_Complete);
			}
		}
	}
	
	public void setAssumeGeneralDiscountAdded(boolean value) {
		reciboDeCliente.setAssumeGeneralDiscountAdded(value);
	}

	protected String getAllocTypes()
	{
		return
			"(" +
			"'" + X_C_AllocationHdr.ALLOCATIONTYPE_CustomerReceipt + "'," + 
			"'" + X_C_AllocationHdr.ALLOCATIONTYPE_AdvancedCustomerReceipt + "'," +
			"'" + X_C_AllocationHdr.ALLOCATIONTYPE_SalesTransaction + "'" +
			")";
	}
	
	/**
	 * El metodo retorna true si:
	 * El campo AD_Field de la Tab 263 (Factura de Cliente) que está relacionado con la columna 
	 * llamada IsExchange, está activo y desplegado.
	 * El metodo retorna false en caso contrario.
	 */
	public boolean showColumnChange() {
		StringBuffer sql = new StringBuffer("SELECT * FROM AD_Field f INNER JOIN AD_Column c ON (c.AD_Column_ID = f.AD_Column_ID) WHERE (f.AD_Tab_ID=263) AND (c.columnname = 'IsExchange') AND (f.isactive = 'Y') AND (f.isdisplayed = 'Y')");

		try {
			PreparedStatement pstmt = DB.prepareStatement(sql.toString());
			ResultSet rs = pstmt.executeQuery();

			if (rs.next()) {
				return true;
			}

			rs.close();
			pstmt.close();
		} catch (SQLException e) {
			log.log(Level.SEVERE, sql.toString(), e);
		}
		return false;
	}
	
	/**
	 * Validación utilizada para valores mostrados por el combo DocumentType de la Ventana Recibo de Cliente
	 */
	public String getDocumentTypeSqlValidation() {
		return " ((C_Doctype.ad_Org_ID = 0) OR (C_Doctype.ad_Org_ID = " + Env.getAD_Org_ID(m_ctx) + "))" + 
			   " AND (C_Doctype.IsReceiptSeq = 'Y') " +
			   " AND (C_Doctype.DocBaseType = 'ARR') ";
	}
	

	public String getBank(Integer value) {
		return ((new X_C_Bank(getCtx(), value, getTrxName())).getName()); 
	}
	
	@Override
	protected POCRType getPOCRType() {
		return POCRType.CUSTOMER_RECEIPT;
	}

	public void setCashID(Integer cashID) {
		this.cashID = cashID;
	}

	public Integer getCashID() {
		return cashID;
	}
	
	public void initCashID(){
		MPOSJournal currentPosJournal = MPOSJournal.getCurrent();
		Integer cashJournalID = null;
		if(currentPosJournal != null){
			cashJournalID = currentPosJournal.getC_Cash_ID();
		}
		setCashID(cashJournalID);
	}

	@Override
	public boolean isAllowAdvanced(){
		return true;
	}

	@Override
	public String getChequeALaOrden(){
		return getBPartner().getName();
	}
	
	@Override
	public String getEfectivoLibroCajaSqlValidation() {
		// Se permite agregar efectivo de cualquier caja, sin importar la moneda
		// Se agrega condición para agregar efectivo solo de cajas con misma fecha que la OP
		//return " C_Cash.DocStatus = 'DR' AND (C_Cash.C_Cashbook_ID IN (SELECT C_Cashbook_ID FROM C_Cashbook cb WHERE cb.C_Currency_ID = @C_Currency_ID@ AND isactive = 'Y')) ";
		return " C_Cash.DocStatus = 'DR' AND date_trunc('day', C_Cash.DateAcct) = date_trunc('day', '@Date@'::timestamp)";
	}
}
