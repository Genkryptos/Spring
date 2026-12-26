import React from 'react';
import { connect } from 'react-redux';
import { Route } from 'react-router-dom';
import Help from './Help';

const mapDispatchToProps = dispatch => ({
  onLogout: () => dispatch({ type: 'LOGOUT' }),
  onExport: () => fetch('/api/export', { method: 'POST' }),
});

class Account extends React.Component {
  constructor(props) {
    super(props);
    this.save = name => ev => {
      ev.preventDefault();
      localStorage.setItem('name', name);
    };
  }

  export(kind) {
    this.exporters[kind]();
  }

  render() {
    return (
      <div>
        <button onClick={this.save('Ann')}>Save</button>
        <button onClick={this.props.onLogout}>Log out</button>
        <button onClick={() => this.export('csv')}>Export</button>
        <Route path="/help">
          <Help />
          <Route path="more"><p>More</p></Route>
        </Route>
      </div>
    );
  }
}

export default connect(null, mapDispatchToProps)(Account);
