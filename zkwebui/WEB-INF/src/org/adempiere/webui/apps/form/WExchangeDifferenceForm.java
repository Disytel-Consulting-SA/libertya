package org.adempiere.webui.apps.form;

import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.math.BigDecimal;

import org.adempiere.webui.component.Button;
import org.adempiere.webui.component.Checkbox;
import org.adempiere.webui.component.Grid;
import org.adempiere.webui.component.GridFactory;
import org.adempiere.webui.component.Label;
import org.adempiere.webui.component.Listbox;
import org.adempiere.webui.component.ListItem;
import org.adempiere.webui.component.Panel;
import org.adempiere.webui.component.Row;
import org.adempiere.webui.component.Rows;
import org.adempiere.webui.component.Window;
import org.adempiere.webui.apps.AEnv;
import org.openXpertya.model.AllocationGenerator;
import org.openXpertya.util.DisplayType;
import org.openXpertya.util.Env;
import org.openXpertya.util.KeyNamePair;
import org.adempiere.webui.panel.ADForm;
import org.zkoss.zul.Hbox;
import org.zkoss.zul.Html;
import org.zkoss.zk.ui.Component;
import org.zkoss.zk.ui.SuspendNotAllowedException;
import org.zkoss.zk.ui.event.Event;
import org.zkoss.zk.ui.event.EventListener;
import org.zkoss.zkex.zul.Borderlayout;
import org.zkoss.zkex.zul.Center;
import org.zkoss.zul.Space;

/**
 * Formulario que se utiliza para mostrar las diferencias de cambio al cobrar
 * Basado en VExchangeDifferenceForm
 * @author dREHER
 */

public class WExchangeDifferenceForm extends Window implements ActionListener {
    /**
	 * 
	 */
	private static final long serialVersionUID = 1L;
	private static final boolean DEBUG = true;
	WOrdenPago ordenCobro; // OP#8516: recibo (WOrdenCobro) u orden de pago
	private Label lblNota; // OP#8516 nota informativa al pie del dialogo
	private Label lblLimit;
    private Label lblExchangeDif;
    private Label lblLimitPercent;
    private Label lblExchangeDifPercnt;
    private Checkbox chckbxEmit;
    private Checkbox chckbxInclude;
    // OP#8787 Tipo de documento del comprobante de diferencia de cambio (solo recibos, y solo si se emite)
    private Row rowDocType;
    private Listbox lstDocType;
    private Button okButton;
    private Button cancelButton;
    
	private final Panel contentPanel = new Panel();
	
	private BigDecimal exchangeDif = null;
	private BigDecimal exchangeDifPercent = null;
	private BigDecimal limit = null;
	private BigDecimal limitPercent = null;
	private boolean shouldEmit = false;
	private boolean isPurchase = false;

	/**
	 * Create the dialog.
	 * @throws InterruptedException 
	 */
	public WExchangeDifferenceForm(WOrdenPago ordenCobro, BigDecimal exchangeDif, BigDecimal exchangeDifPercent, BigDecimal limit, BigDecimal limitPercent, boolean shouldEmit) throws InterruptedException {
		this.ordenCobro = ordenCobro;
		this.isPurchase = !ordenCobro.getModel().isSOTrx(); // OP#8516
		this.setTitle(isPurchase ? "Emitir/Incluir Crédito/Débito de Proveedor" : "Emitir/Incluir Nota de Cred/Deb");
		this.setWidth("640px"); // OP#8516: mas ancha para ver bien los importes
		// Sin alto fijo: con el theme modern las filas son mas altas y el alto
		// fijo cortaba los botones
		this.setStyle("border: solid; 2px; padding: 2px;");
		
		this.exchangeDif = exchangeDif;
		this.exchangeDifPercent = exchangeDifPercent;
		this.limit = limit;
		this.limitPercent = limitPercent;
		this.shouldEmit = shouldEmit;
		
		initForm();
		
	}
	
	protected void initForm() {
		
		Html customHtml = new Html();
		customHtml.setContent("<div>&nbsp;<br></div>");
		
		Label lblTitulo = new Label();
		lblTitulo.setText("Emitir y/o incluír en el cobro de las Notas de Crédito o Notas de Débito que correspondan.");
		lblTitulo.setWidth("100%");
		
		if (isPurchase) {
			lblTitulo.setText("Emitir y/o incluir en el pago los Créditos o Débitos de Proveedor por diferencia de cambio que correspondan.");
		}
		
		Label lblSubtitulo = new Label();
		lblSubtitulo.setText("Si una factura en moneda extranjera se cobrará en la misma moneda, por favor active ambas opciones: Emitir/Incluir");
		if (isPurchase) {
			lblSubtitulo.setText("Para cancelar el saldo de una factura en moneda extranjera, active ambas opciones: Emitir/Incluir");
		}
		lblSubtitulo.setWidth("100%");
		lblSubtitulo.setStyle("font-weight: bold;");
		
		okButton = new Button("");
		okButton.setImage("images/Ok24.png");
		okButton.addEventListener("onClick", new EventListener() {
            public void onEvent(Event evt) throws Exception {
            	actionPerformedOK(evt);
            }
        });
		
		cancelButton = new Button("");
		cancelButton.setImage("images/Cancel24.png");
		cancelButton.addEventListener("onClick", new EventListener() {
            public void onEvent(Event evt) throws Exception {
            	actionPerformedKO(evt);
            }
        });
		
		// Agrego titulo
		this.appendChild(lblTitulo);
		this.appendChild(new Space());
		
		this.appendChild(lblSubtitulo);
		this.appendChild(customHtml);

		// Controles intermedios
		this.appendChild(createGrid());

		// OP#8516 Nota informativa (por ejemplo, que el importe es provisorio)
		lblNota = new Label("");
		lblNota.setWidth("100%");
		lblNota.setStyle("font-style: italic; display: block; margin-top: 8px;");
		this.appendChild(lblNota);

		// Botones a la derecha
		Html buttonsSpacer = new Html();
		buttonsSpacer.setContent("<div>&nbsp;<br></div>");
		this.appendChild(buttonsSpacer);
		
		Panel pnlButtonRight = new Panel();
        pnlButtonRight.appendChild(okButton);
        pnlButtonRight.appendChild(cancelButton);
        pnlButtonRight.setAlign("right");
        pnlButtonRight.setWidth("100%");
		
		this.appendChild(pnlButtonRight);
		
		debug("Creo los controles generales y la ventana...");
		
	}

	/**
	 * OP#8516 Muestra una nota informativa al pie del diálogo.
	 */
	public void setNota(String nota) {
		lblNota.setValue(nota == null ? "" : nota);
	}

	/**
	 * OP#8516 Formatea un importe con separador de miles y 2 decimales para facilitar la lectura.
	 */
	private static String formatAmount(BigDecimal amount) {
		if (amount == null) {
			return "";
		}
		return DisplayType.getNumberFormat(DisplayType.Amount, AEnv.getLanguage(Env.getCtx())).format(amount);
	}

	private Component createGrid() {
		Label lblNewLabel_1 = new Label("Diferencia %:");
		
		lblExchangeDifPercnt = new Label(formatAmount(exchangeDifPercent));
		lblLimitPercent = new Label(formatAmount(limitPercent));
		
		Label lblNewLabel_2 = new Label("Diferencia $:");
		
		lblLimit = new Label(formatAmount(limit));
		
		lblExchangeDif = new Label(formatAmount(exchangeDif));
		
		chckbxInclude = new Checkbox();
		chckbxInclude.setText("Incluir");
		
		chckbxEmit = new Checkbox();
		chckbxEmit.setText("Emitir");
		chckbxEmit.setSelected(shouldEmit);
		chckbxEmit.addActionListener(new EventListener() {
			
			@Override
			public void onEvent(Event arg0) throws Exception {
				if (chckbxEmit.isSelected()) {
                	chckbxInclude.setEnabled(true);
                } else {
                	chckbxInclude.setEnabled(false);
                	chckbxInclude.setSelected(false);
                }
				setDocTypeVisible(chckbxEmit.isSelected());
			}
		});
		
		Label lblNewLabel_3 = new Label("Límite %:");
		Label lblNewLabel_4 = new Label("Límite $:");
		
		Grid grid = new Grid();

		Rows rows = new Rows();
		
		Row row = rows.newRow();
		row.setSpans("4");
		row.appendChild(new Space());
		
		row = rows.newRow();
		// Dif porcentaje
		row.appendChild(lblNewLabel_1);
		row.appendChild(lblExchangeDifPercnt.rightAlign());
		
		// Dif pesos
		row.appendChild(lblNewLabel_2);
		row.appendChild(lblExchangeDif.rightAlign());
		
		
		row = rows.newRow();
		// Limite porcentaje
		row.appendChild(lblNewLabel_3);
		row.appendChild(lblLimitPercent.rightAlign());
				
		// Limite pesos
		row.appendChild(lblNewLabel_4);
		row.appendChild(lblLimit.rightAlign());
		
		// Emitir e Incluir
		row = rows.newRow();
		row.appendChild(new Space());
		row.appendChild(chckbxEmit);
		row.appendChild(new Space());
		row.appendChild(chckbxInclude);
		
		// OP#8787 En recibos, al emitir el usuario puede elegir el tipo de documento (nota de débito o crédito,
		// fiscal o interna). Si no toca nada se mantiene el valor por defecto.
		if (!isPurchase) {
			lstDocType = new Listbox();
			lstDocType.setMold("select");
			lstDocType.setRows(1);
			lstDocType.appendItem("Por defecto (configuración actual)", Integer.valueOf(0));
			boolean isCredit = exchangeDif != null && exchangeDif.signum() < 0;
			for (KeyNamePair docType : AllocationGenerator.getExchangeDifDocTypes(Env.getCtx(), isCredit, ordenCobro.getModel().getBPartner())) {
				lstDocType.appendItem(docType.getName(), Integer.valueOf(docType.getKey()));
			}
			lstDocType.setSelectedIndex(0);
			
			rowDocType = rows.newRow();
			rowDocType.appendChild(new Label("Tipo de documento:"));
			rowDocType.appendChild(lstDocType);
			rowDocType.setSpans("1,3");
			rowDocType.setVisible(shouldEmit);
		}
		
		row = rows.newRow();
		row.setSpans("4");
		row.appendChild(new Space());
		
		debug("Creo los controles intermedios...");
		
		grid.appendChild(rows);
		
		return grid;
	}

	/**
	 * OP#8787 Muestra u oculta la elección del tipo de documento: solo se ve cuando se tilda Emitir.
	 */
	private void setDocTypeVisible(boolean visible) {
		if (rowDocType != null) {
			rowDocType.setVisible(visible);
			if (!visible) {
				lstDocType.setSelectedIndex(0);
			}
		}
	}

	private void debug(String string) {
		if(DEBUG)
			System.out.println("WExchangeDifferenceFrom. " + string);
		
	}

	public void actionPerformedOK(Event e) {
			// Se settean los valores de Emitir / Incluir en la Vista y el Modelo.
			this.ordenCobro.setCintoloEmit(chckbxEmit.isSelected());
			this.ordenCobro.setCintoloInclude(chckbxInclude.isSelected());
			// OP#8787 Tipo de documento elegido (0 = valor por defecto)
			int docTypeID = 0;
			if (lstDocType != null && chckbxEmit.isSelected() && lstDocType.getSelectedItem() != null
					&& lstDocType.getSelectedItem().getValue() instanceof Integer) {
				docTypeID = (Integer) lstDocType.getSelectedItem().getValue();
			}
			this.ordenCobro.setCintoloExchangeDifDocTypeID(docTypeID);
			this.ordenCobro.setContinue(true);
			
			// Se cierra la ventana
			// this.setVisible(false);
			this.dispose();
	}

	public void actionPerformedKO(Event e) {
		this.ordenCobro.setContinue(false);
		// Se cierra la ventana
		// this.setVisible(false);
		this.dispose();
	}


	@Override
	public void actionPerformed(ActionEvent e) {
		// TODO Auto-generated method stub
		
	}
}
