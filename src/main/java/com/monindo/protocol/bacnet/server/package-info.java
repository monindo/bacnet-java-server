/**
 * The BACnet server: {@link com.monindo.protocol.bacnet.server.BACnetServer}, its objects, and the policies that
 * decide what the network can change.
 *
 * <p>Start with {@link com.monindo.protocol.bacnet.server.BACnetServer}: its description shows how to make a server,
 * and lists the requests that it refuses until the application allows them.
 *
 * <table class="striped">
 *   <caption>Types of the package</caption>
 *   <thead>
 *     <tr><th scope="col">Type</th><th scope="col">Use</th></tr>
 *   </thead>
 *   <tbody>
 *     <tr><th scope="row">{@link com.monindo.protocol.bacnet.server.BACnetServer},
 *         {@link com.monindo.protocol.bacnet.server.ServerLimits}</th>
 *         <td>the server, its options and its limits</td></tr>
 *     <tr><th scope="row">{@link com.monindo.protocol.bacnet.server.LocalObject}</th>
 *         <td>an object that the server serves</td></tr>
 *     <tr><th scope="row">{@link com.monindo.protocol.bacnet.server.EdeImport},
 *         {@link com.monindo.protocol.bacnet.server.EdeImportOptions},
 *         {@link com.monindo.protocol.bacnet.server.EdeDevice},
 *         {@link com.monindo.protocol.bacnet.server.EdeImportIssue},
 *         {@link com.monindo.protocol.bacnet.server.EdeImportException}</th>
 *         <td>make the objects of one device, or of each virtual device of a gateway, from an EDE set</td></tr>
 *     <tr><th scope="row">{@link com.monindo.protocol.bacnet.server.WritePolicy},
 *         {@link com.monindo.protocol.bacnet.server.DeviceControlPolicy},
 *         {@link com.monindo.protocol.bacnet.server.ObjectManagementPolicy},
 *         {@link com.monindo.protocol.bacnet.server.ListElementPolicy},
 *         {@link com.monindo.protocol.bacnet.server.FileWritePolicy},
 *         {@link com.monindo.protocol.bacnet.server.AlarmAcknowledgementPolicy}</th>
 *         <td>decide which requests from the network the server executes</td></tr>
 *     <tr><th scope="row">{@link com.monindo.protocol.bacnet.server.RemoteWrite},
 *         {@link com.monindo.protocol.bacnet.server.RemoteDeviceControl},
 *         {@link com.monindo.protocol.bacnet.server.RemoteObjectManagement},
 *         {@link com.monindo.protocol.bacnet.server.RemoteListChange},
 *         {@link com.monindo.protocol.bacnet.server.RemoteFileWrite},
 *         {@link com.monindo.protocol.bacnet.server.RemoteAlarmAcknowledgement},
 *         {@link com.monindo.protocol.bacnet.server.RemoteRequest},
 *         {@link com.monindo.protocol.bacnet.server.TimeSynchronization}</th>
 *         <td>the requests, as the policies, the handlers and the listeners get them</td></tr>
 *     <tr><th scope="row">{@link com.monindo.protocol.bacnet.server.ScheduledWrite}</th>
 *         <td>a write that a Schedule object of the server made, or could not make</td></tr>
 *     <tr><th scope="row">{@link com.monindo.protocol.bacnet.server.TimeMaster}</th>
 *         <td>who gets the time of the server, and when</td></tr>
 *     <tr><th scope="row">{@link com.monindo.protocol.bacnet.server.StateStore},
 *         {@link com.monindo.protocol.bacnet.server.StoredState},
 *         {@link com.monindo.protocol.bacnet.server.StateBatch}</th>
 *         <td>keep what the network changed across restarts</td></tr>
 *     <tr><th scope="row">{@link com.monindo.protocol.bacnet.server.ScNetworkPort},
 *         {@link com.monindo.protocol.bacnet.server.ScHub},
 *         {@link com.monindo.protocol.bacnet.server.ScDirectAccept},
 *         {@link com.monindo.protocol.bacnet.server.ScPortStore},
 *         {@link com.monindo.protocol.bacnet.server.ScPortChanges},
 *         {@link com.monindo.protocol.bacnet.server.ScCsrSigner}</th>
 *         <td>a BACnet/SC server: its Network Port, its hub function and its direct connections</td></tr>
 *     <tr><th scope="row">{@link com.monindo.protocol.bacnet.server.ServerStatistics}</th>
 *         <td>the counters of a server</td></tr>
 *   </tbody>
 * </table>
 */
package com.monindo.protocol.bacnet.server;
