package extracttocte.handlers;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.jface.dialogs.InputDialog;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.jface.viewers.ArrayContentProvider;
import org.eclipse.jface.viewers.LabelProvider;
import org.eclipse.jface.viewers.Viewer;
import org.eclipse.jface.viewers.ViewerComparator;
import org.eclipse.jface.window.Window;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.dialogs.ListDialog;
import org.eclipse.ui.handlers.HandlerUtil;
import org.eclipse.ui.texteditor.ITextEditor;
import com.github.vertical_blank.sqlformatter.SqlFormatter;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.Select;
public class SampleHandler extends AbstractHandler {

	@Override
	public Object execute(ExecutionEvent event) throws ExecutionException {
		try {
			IWorkbenchWindow window = HandlerUtil.getActiveWorkbenchWindowChecked(event);
			IWorkbenchPage page = window.getActivePage();
			IEditorPart editorPart = page.getActiveEditor();
			if (!(editorPart instanceof ITextEditor)) {
				return null;
			}
			ITextEditor editor = (ITextEditor) editorPart;
			IDocument document = editor.getDocumentProvider().getDocument(editor.getEditorInput());
			ITextSelection selection = (ITextSelection) editor.getSelectionProvider().getSelection();
			String originalSelectedText = selection.getText();
			if (originalSelectedText == null || originalSelectedText.trim().isEmpty()) {
				return null;
			}
			// Parse the selected text and normalize if it's a ParenthesedSelect
			Statement stmt;
			try {
				stmt = CCJSqlParserUtil.parse(originalSelectedText);
			}
			catch (Exception e) {
				// not a valid statement
				return null;
			}
			Select selectStmt = null;
			String text = null;
			if (stmt instanceof ParenthesedSelect) {
				ParenthesedSelect ps = (ParenthesedSelect) stmt;
				selectStmt = ps.getSelect();
				text = "";
			}
			else if (stmt instanceof Select) {
				selectStmt = (Select) stmt;
				text = "select * from ";
			}
			if (selectStmt == null) {
				// not a SELECT statement
				return null;
			}
			// Use the string form of the inner Select (this will be used to find/replace in the full SQL)
			String selectTextNormalized = selectStmt.toString();
			// Now parse the whole document to detect existing WITH items
			String fullSql = document.get();
			Select fullStmt = (Select) CCJSqlParserUtil.parse(fullSql);
			List<String> existingWithStrings = new ArrayList<>();
			List<?> withs = fullStmt.getWithItemsList();
			if (withs != null) {
				for (Object w : withs) {
					if (w != null) {
						existingWithStrings.add(w.toString());
					}
				}
			}
			String cteName;
			// Ask for CTE name first
			InputDialog nameDlg = new InputDialog(window.getShell(), "Extrair para CTE", "Nome do CTE:", null, null);
			if (nameDlg.open() != Window.OK) {
				return null;
			}
			cteName = nameDlg.getValue();
			if (cteName == null || cteName.trim().isEmpty()) {
				return null;
			}
			// Build new WithItem string from the selected Select
			String newWithString = cteName + " AS (\n" + selectTextNormalized + "\n)";
			// Replace the selected select directly inside fullSql (document) -> fullSql
			int selOffset = selection.getOffset();
			int selLength = selection.getLength();
			if (selOffset >= 0 && selOffset + selLength <= fullSql.length()) {
				fullSql = fullSql.substring(0, selOffset) + " " + text + cteName + " " + fullSql.substring(selOffset + selLength);
			}
			fullStmt = (Select) CCJSqlParserUtil.parse(fullSql);
			fullStmt.setWithItemsList(null);
			fullSql = fullStmt.toString();
			String updatedSql;
			if (!existingWithStrings.isEmpty()) {
				// Extract names from existingWithStrings (try to get prefix before ' AS')
				String[] names = new String[existingWithStrings.size()];
				for (int i = 0; i < existingWithStrings.size(); i++) {
					String s = existingWithStrings.get(i);
					String up = s.toUpperCase();
					int asIdx = up.indexOf(" AS ");
					if (asIdx > 0) {
						names[i] = s.substring(0, asIdx).trim();
					}
					else {
						// fallback: take until first space
						int sp = s.indexOf(' ');
						names[i] = (sp > 0) ? s.substring(0, sp).trim() : s;
					}
				}
				ListDialog selDialog = new ListDialog(window.getShell());
				selDialog.setContentProvider(ArrayContentProvider.getInstance());
				selDialog.setLabelProvider(new LabelProvider());
				// preserve insertion order by providing the names array as input (ArrayContentProvider preserves order)
				selDialog.setInput(names);
				selDialog.setTitle("CTEs existentes");
				selDialog.setMessage("Selecione um CTE existente para posicionar o novo CTE:");
				if (selDialog.open() != Window.OK) {
					return null;
				}
				Object[] results = selDialog.getResult();
				if (results == null || results.length == 0) {
					return null;
				}
				String chosen = (String) results[0];
				int chosenIndex = -1;
				for (int i = 0; i < names.length; i++) {
					if (names[i].equals(chosen)) {
						chosenIndex = i;
						break;
					}
				}
				if (chosenIndex < 0) {
					return null;
				}
				// Ask above or below
				MessageDialog posDlg = new MessageDialog(window.getShell(), "Posição", null, "Deseja inserir o novo CTE acima ou abaixo do CTE selecionado?", MessageDialog.QUESTION, new String[] { "Acima", "Abaixo", "Cancelar" }, 0);
				int pos = posDlg.open();
				if (pos == 2) {
					return null;
				}
				int insertIndex = chosenIndex + (pos == 1 ? 1 : 0);
				// Build new list of with strings with insertion
				List<String> newWithList = new ArrayList<>(existingWithStrings);
				newWithList.add(insertIndex, newWithString);
				// Build the WITH clause
				StringBuilder withClause = new StringBuilder();
				withClause.append("WITH " + String.join(",", newWithList));
				updatedSql = withClause.toString() + " " + fullSql;
			}
			else {
				// No existing WITH found or couldn't parse full document; create a new WITH at top
				String cteBlock = "WITH " + cteName + " AS (\n" + selectTextNormalized + "\n)\n\n";
				// insert the CTE and use fullSql so selection is already substituted
				updatedSql = cteBlock + fullSql;
			}
			// Format using vertical-blank sql-formatter (direct call)
			String finalSql = updatedSql;
			finalSql = SqlFormatter.format(updatedSql);
			document.replace(0, document.getLength(), finalSql);
		}
		catch (Exception e) {
			throw new ExecutionException("Handler execution failed", e);
		}
		return null;
	}

}