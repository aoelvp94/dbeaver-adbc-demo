/*
 * DBeaver - Universal Database Manager
 * Copyright (C) 2010-2026 DBeaver Corp and others
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jkiss.dbeaver.ext.adbc.ui;

import org.eclipse.jface.dialogs.IDialogPage;
import org.eclipse.swt.SWT;
import org.eclipse.swt.events.SelectionListener;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Text;
import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.ext.adbc.AdbcConstants;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;
import org.jkiss.dbeaver.ui.DBeaverIcons;
import org.jkiss.dbeaver.ui.IDialogPageProvider;
import org.jkiss.dbeaver.ui.UIUtils;
import org.jkiss.dbeaver.ui.controls.TextWithOpenFile;
import org.jkiss.dbeaver.ui.dialogs.connection.ConnectionPageWithAuth;
import org.jkiss.dbeaver.ui.dialogs.connection.DriverPropertiesDialogPage;
import org.jkiss.utils.CommonUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * Connection settings of an ADBC driver: the database, and the native library that opens it.
 */
public class AdbcConnectionPage extends ConnectionPageWithAuth implements IDialogPageProvider {

    // DuckDB and SQLite open a file; the others take an address. The defaults of custom drivers are not in plugin.xml.
    // The wizard keeps one page for all ADBC drivers, so the page has all controls and shows those that apply.
    private final List<Control> fileControls = new ArrayList<>();
    private final List<Control> addressControls = new ArrayList<>();
    private final List<Control> customControls = new ArrayList<>();
    private TextWithOpenFile fileText;
    private TextWithOpenFile libraryText;
    private Text addressText;
    private Text entrypointText;
    private Text databaseOptionText;
    private Button installButton;
    private Label loginHint;
    private Composite page;
    private boolean loading;

    @Override
    public void createControl(@NotNull Composite parent) {
        page = new Composite(parent, SWT.NONE);
        page.setLayout(new GridLayout(1, false));
        page.setLayoutData(new GridData(GridData.FILL_BOTH));

        Composite database = UIUtils.createTitledComposite(page, "Database", 2, GridData.FILL_HORIZONTAL);
        fileControls.add(UIUtils.createControlLabel(database, "Database file"));
        fileText = createFileField(database, "Database file");
        fileText.getTextControl().setMessage("Path of the database file, or :memory:");
        fileControls.add(fileText.getPanel());
        addressText = createTextField(database, "Database URI", addressControls);

        Composite library = UIUtils.createTitledComposite(page, "ADBC driver", 2, GridData.FILL_HORIZONTAL);
        UIUtils.createControlLabel(library, "Driver library");
        libraryText = createFileField(library, "ADBC driver library");
        UIUtils.createEmptyLabel(library, 1, 1);
        installButton = UIUtils.createPushButton(library, "Install driver...", null, SelectionListener.widgetSelectedAdapter(
            e -> AdbcDriverInstaller.install(getInstallableDriver())));
        installButton.setToolTipText("Download the driver with dbc, the ADBC driver manager");
        entrypointText = createTextField(library, "Entrypoint", customControls);
        entrypointText.setMessage("Empty: found by the driver manager");
        databaseOptionText = createTextField(library, "Database option", customControls);
        databaseOptionText.setToolTipText("Name of the driver's option that takes the database URI");

        createAuthPanel(page, 1);
        addressControls.add(getAuthPanelComposite());
        loginHint = new Label(page, SWT.WRAP);
        loginHint.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        createDriverPanel(page);
        setControl(page);
    }

    @NotNull
    private TextWithOpenFile createFileField(@NotNull Composite parent, @NotNull String dialogTitle) {
        // No extension filter: drivers and databases have many, and macOS wheels ship .so files
        TextWithOpenFile field = new TextWithOpenFile(parent, dialogTitle, new String[]{"*"}, true);
        field.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        field.getTextControl().addModifyListener(e -> changed());
        return field;
    }

    @NotNull
    private Text createTextField(@NotNull Composite parent, @NotNull String label, @NotNull List<Control> controls) {
        controls.add(UIUtils.createControlLabel(parent, label));
        Text field = new Text(parent, SWT.BORDER);
        field.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        field.addModifyListener(e -> changed());
        controls.add(field);
        return field;
    }

    private void showDriverControls() {
        boolean embedded = isEmbedded();
        fileControls.forEach(control -> UIUtils.setControlVisible(control, embedded));
        addressControls.forEach(control -> UIUtils.setControlVisible(control, !embedded));
        String defaultDriver = defaultValue(AdbcConstants.PARAM_DRIVER);
        customControls.forEach(control -> UIUtils.setControlVisible(control, defaultDriver.isEmpty()));
        addressText.setMessage(CommonUtils.notEmpty(site.getDriver().getSampleURL()));
        libraryText.getTextControl().setMessage(defaultDriver.isEmpty()
            ? "Library file, or name of an installed driver"
            : "Empty: the installed driver '" + defaultDriver + "'");
        databaseOptionText.setMessage("Empty: " + CommonUtils.toString(
            site.getDriver().getDriverParameter(AdbcConstants.PARAM_DATABASE_OPTION), AdbcConstants.DEFAULT_DATABASE_OPTION));
        String hint = defaultValue(AdbcConstants.PARAM_LOGIN_HINT);
        loginHint.setText(hint);
        UIUtils.setControlVisible(loginHint, !hint.isEmpty());
        page.layout(true, true);
    }

    private boolean isEmbedded() {
        return site.getDriver().isEmbedded();
    }

    /** The driver that the connection finds by its name, or an empty text if it uses a library file. */
    @NotNull
    private String getInstallableDriver() {
        String library = libraryText.getText().trim();
        String driver = library.isEmpty() ? defaultValue(AdbcConstants.PARAM_DRIVER) : library;
        return AdbcDriverInstaller.isDriverName(driver) ? driver : "";
    }

    private void changed() {
        installButton.setEnabled(!getInstallableDriver().isEmpty());
        if (!loading) {
            site.updateButtons();
        }
    }

    @NotNull
    private String defaultValue(@NotNull String parameter) {
        return CommonUtils.toString(site.getDriver().getDriverParameter(parameter), "");
    }

    @NotNull
    private String getDatabase() {
        return (isEmbedded() ? fileText.getText() : addressText.getText()).trim();
    }

    @Override
    public boolean isComplete() {
        return !getDatabase().isEmpty()
            && !(libraryText.getText().isBlank() && defaultValue(AdbcConstants.PARAM_DRIVER).isEmpty())
            && super.isComplete();
    }

    @Override
    public void loadSettings() {
        loading = true;
        try {
            showDriverControls();
            super.loadSettings();
            DBPConnectionConfiguration configuration = site.getActiveDataSource().getConnectionConfiguration();
            String database = CommonUtils.notEmpty(configuration.getDatabaseName());
            fileText.setText(isEmbedded() ? database : "");
            addressText.setText(isEmbedded() ? "" : database);
            entrypointText.setText(load(configuration, AdbcConstants.PARAM_ENTRYPOINT));
            databaseOptionText.setText(load(configuration, AdbcConstants.PARAM_DATABASE_OPTION));
            libraryText.setText(load(configuration, AdbcConstants.PARAM_DRIVER));
        } finally {
            loading = false;
        }
        changed();
    }

    @Override
    public void saveSettings(@NotNull DBPDataSourceContainer dataSource) {
        DBPConnectionConfiguration configuration = dataSource.getConnectionConfiguration();
        configuration.setDatabaseName(getDatabase());
        save(configuration, AdbcConstants.PARAM_DRIVER, libraryText.getText());
        if (defaultValue(AdbcConstants.PARAM_DRIVER).isEmpty()) {
            save(configuration, AdbcConstants.PARAM_ENTRYPOINT, entrypointText.getText());
            save(configuration, AdbcConstants.PARAM_DATABASE_OPTION, databaseOptionText.getText());
        }
        super.saveSettings(dataSource); // builds the URL from the settings above
    }

    /** Connections made with a connection string ({@code prop.adbc.driver=...}) have these as driver properties. */
    @NotNull
    private static String load(@NotNull DBPConnectionConfiguration configuration, @NotNull String name) {
        String value = configuration.getProviderProperty(name);
        return CommonUtils.notEmpty(CommonUtils.isEmpty(value) ? configuration.getProperty(name) : value);
    }

    private static void save(@NotNull DBPConnectionConfiguration configuration, @NotNull String name, @NotNull String value) {
        configuration.getProperties().remove(name);
        if (value.isBlank()) {
            configuration.removeProviderProperty(name);
        } else {
            configuration.setProviderProperty(name, value.trim());
        }
    }

    @Override
    public Image getImage() {
        return DBeaverIcons.getImage(site.getDriver().getIconBig());
    }

    @Nullable
    @Override
    public IDialogPage[] getDialogPages(boolean extrasOnly, boolean forceCreate) {
        return extrasOnly ? null : new IDialogPage[]{new DriverPropertiesDialogPage(this)};
    }
}
