package org.openXpertya.process;

import java.util.List;
import java.util.Map;

import org.openXpertya.model.CalloutInvoiceExt;
import org.openXpertya.model.MDocType;
import org.openXpertya.model.MInvoice;
import org.openXpertya.model.MPOS;
import org.openXpertya.model.MPOSJournal;
import org.openXpertya.model.MPOSLetter;
import org.openXpertya.util.CLogger;
import org.openXpertya.util.Env;
import org.openXpertya.util.HTMLMsg;
import org.openXpertya.util.HTMLMsg.HTMLList;
import org.openXpertya.util.Msg;
import org.openXpertya.util.Trx;
import org.openXpertya.util.Util;

public class ChangePaymentRuleProcess extends AbstractSvrProcess {

	@Override
	protected String doIt() throws Exception {
		HTMLMsg msg = new HTMLMsg();
		HTMLList list = msg.createList("Final", "ul");
		// Si las formas de pago del comprobante parámetro y destino del proceso son iguales, error
		MInvoice invoice = new MInvoice(getCtx(), (Integer) getParametersValues().get("C_INVOICE_ID"), get_TrxName());
		if(invoice.getPaymentRule().equals((String)getParametersValues().get("PAYMENTRULE"))){
			throw new Exception(Msg.getMsg(getCtx(), "SamePaymentRule"));
		}
		
		// Copiar los valores del comprobante parámetro sobre uno nuevo y anular
		// el que viene por parámetro
		// Copiar los valores
		boolean localeARActive = CalloutInvoiceExt.ComprobantesFiscalesActivos();
		MDocType invoiceDoctype = new MDocType(getCtx(), invoice.getC_DocTypeTarget_ID(), get_TrxName());
		MDocType copyDocType = invoiceDoctype;
		invoice.setSkipExtraValidations(true);
		invoice.setSkipModelValidations(true);
		if (localeARActive & invoice.isSOTrx()) {

			// Se obtiene el tipo de documento a generar en base al comprobante copia.
			// Obtener el punto de venta:
			// 1) Desde la caja diaria, priorizando la personalización de
			// punto de venta por letra de la config del tpv asociada a ella
			// 2) Desde la config de TPV, si es que posee una sola,
			// priorizando la personalización de punto de venta por letra
			// 3) Desde la factura a anular
			Integer ptoVenta = null;
			String letra = invoice.getLetra();
			// 1)
			if (MPOSJournal.isActivated()) {
				ptoVenta = MPOSJournal.getCurrentPOSNumber(letra);
			}
			// 2)
			if (Util.isEmpty(ptoVenta, true)) {
				List<MPOS> pos = MPOS.get(getCtx(),
						Env.getAD_Org_ID(getCtx()),
						Env.getAD_User_ID(getCtx()), get_TrxName());
				if (pos.size() == 1) {
					Map<String, Integer> letters = MPOSLetter
							.getPOSLetters(pos.get(0).getID(),
									get_TrxName());
					ptoVenta = letters.get(letra) != null ? letters
							.get(letra) : pos.get(0).getPOSNumber();
				}
			}
			// 3)
			if (Util.isEmpty(ptoVenta, true)) {
				ptoVenta = invoice.getPuntoDeVenta();
			}
			// Se obtiene el tipo de documento del contramovimiento.
			copyDocType = MDocType.getDocType(getCtx(), invoice.getAD_Org_ID(),
					invoiceDoctype.getBaseKey(), invoice.getLetra(), ptoVenta,
					get_TrxName());
			// Error si no se encuentra el tipo de documento
			if(copyDocType == null){
				throw new Exception(
						Msg.getMsg(getCtx(), "LARDocTypeNotFounded", new Object[] { ptoVenta, invoice.getLetra() }));
			}
		}
		// Copiar los valores del comprobante parámetro
		MInvoice invoiceCopy = MInvoice.copyFrom(invoice, Env.getDate(), copyDocType.getID(), invoice.isSOTrx(), false,
				get_TrxName(), true, true, true, !invoice.isSOTrx(), false, false);
		invoiceCopy.setPaymentRule((String)getParametersValues().get("PAYMENTRULE"));	
		// dREHER 10 de diciembre de 2026 la NC nueva debe quedar asociada al mismo comprobante origen que la
		// NC que reemplaza, no a la NC anulada (el ticket la informaba como "Factura" asociada)
		if (MDocType.DOCBASETYPE_ARCreditMemo.equals(copyDocType.getDocBaseType())
				&& invoice.getC_Invoice_Orig_ID() > 0) {
			invoiceCopy.setC_Invoice_Orig_ID(invoice.getC_Invoice_Orig_ID());
		}
		if(!invoiceCopy.save()){
			throw new Exception(CLogger.retrieveErrorAsString());
		}
		
		// Anular el comprobante parámetro

		// dREHER ignorar control de borrador ya que por el momento el comprobante copia sigue estando en ese estado...
		invoice.setIgnoreDraftValidation(true);
		// dREHER 10 de diciembre de 2026 no emitir CAE/impresion fiscal dentro de esta transaccion
		invoice.skipFiscalProcess = true;
		if(!DocumentEngine.processAndSave(invoice, MInvoice.DOCACTION_Void, false)){
			throw new Exception(errorMsg("No se pudo anular el comprobante " + invoice.getDocumentNo(),
					invoice.getProcessMsg()));
		}
		
		// Completar el comprobante parámetro
		invoiceCopy.setFiscalAlreadyPrinted(false);
		invoiceCopy.setIgnoreDraftValidation(true);
		// dREHER 10 de diciembre de 2026 no emitir CAE/impresion fiscal dentro de esta transaccion
		invoiceCopy.setIgnoreFiscalPrint(true);
		invoiceCopy.setIgnoreCAEGeneration(true);
		if(!DocumentEngine.processAndSave(invoiceCopy, MInvoice.DOCACTION_Complete, false)){
			throw new Exception(errorMsg("No se pudo completar el comprobante nuevo " + invoiceCopy.getDocumentNo(),
					invoiceCopy.getProcessMsg()));
		}
		
		MInvoice reversal = invoice.getReversalInvoice(get_TrxName());
		
		// dREHER 10 de diciembre de 2026 confirmar TODOS los documentos antes de imprimir. Si la impresion
		// o el CAE fallan, quedan correctos en Libertya y pendientes de gestion (igual que en devoluciones)
		Trx trx = Trx.get(get_TrxName(), false);
		if (trx == null || !trx.commit()) {
			throw new Exception("No se pudieron confirmar los comprobantes. No se imprimio nada.");
		}
		
		msg.createAndAddListElement(String.valueOf(invoice.getID()),
				Msg.getMsg(getCtx(), "VoidedDocument") + " : " + invoice.getDocumentNo(), list);
		msg.createAndAddListElement(String.valueOf(invoiceCopy.getID()),
				Msg.getMsg(getCtx(), "DocumentCreated") + " : " + invoiceCopy.getDocumentNo(), list);
		
		// Primero la reversion y luego el comprobante nuevo
		if (reversal != null) {
			emitirFiscal(reversal.getC_Invoice_ID(), msg, list);
		}
		emitirFiscal(invoiceCopy.getC_Invoice_ID(), msg, list);
		msg.addList(list);
		
		return msg.toString();
	}

	/**
	 * Genera CAE o imprime fiscalmente un comprobante ya confirmado, en una
	 * transaccion propia. Nunca lanza excepcion: ante un error el comprobante
	 * queda pendiente de gestion y se informa en el resultado del proceso.
	 * 
	 * dREHER 10 de diciembre de 2026
	 */
	private void emitirFiscal(int invoiceID, HTMLMsg msg, HTMLList list) {
		String error = null;
		String documentNo = String.valueOf(invoiceID);
		Trx trx = null;
		try {
			trx = Trx.get(Trx.createTrxName("CambioFormaPagoFiscal"), true);
			trx.start();
			MInvoice doc = new MInvoice(getCtx(), invoiceID, trx.getTrxName());
			documentNo = doc.getDocumentNo();
			doc.skipFiscalProcess = true;
			doc.doFiscalProcess(doc, doc.getNumeroComprobante());
			error = doc.getProcessMsg();
			// Persiste las marcas de gestion (impreso, CAE, ticket cancelado)
			if (!doc.save()) {
				error = errorMsg("No se pudo guardar el estado fiscal", CLogger.retrieveErrorAsString());
			}
			if (!trx.commit()) {
				error = "No se pudo confirmar el estado fiscal";
			}
		} catch (Throwable e) {
			error = errorMsg("Error al gestionar el comprobante", e.getMessage());
			if (trx != null) {
				trx.rollback();
			}
		} finally {
			if (trx != null) {
				trx.close();
			}
		}
		
		if (!Util.isEmpty(error, true)) {
			log.severe("Comprobante " + documentNo + " pendiente de gestion: " + error);
			msg.createAndAddListElement(invoiceID + "-pendiente",
					"Comprobante " + documentNo + " PENDIENTE DE GESTION: " + error, true, list);
		}
	}
	
	/** Evita mensajes de error vacios, que impiden diagnosticar la falla */
	private String errorMsg(String contexto, String detalle) {
		if (Util.isEmpty(detalle, true)) {
			detalle = CLogger.retrieveErrorAsString();
		}
		return contexto + (Util.isEmpty(detalle, true) ? " (sin detalle, revisar log)" : ": " + detalle);
	}

}
